/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Port of manager_server/core/deployment/runner.py.
 *
 * <p>Deployment subprocess executor: runs {@code deploy.sh} on behalf of a task, collects structured progress and
 * logs, and supports cancellation and timeout. The progress line contract is described in the "programmatic call"
 * section of {@code deploy/jiuwenswarm-ee/README.md}: {@code @@DEPLOY_JSON@@{"event":"phase|component|summary",...}}
 * (all values are strings). Python starts the subprocess in its own session/process group
 * ({@code start_new_session}) and terminates the whole group with {@code killpg} on cancel/timeout; the JVM cannot
 * create a process group, so this port signals the process and all of its descendants
 * ({@link ProcessHandle#descendants()}). deploy.sh is idempotent: re-submitting a task after an interruption
 * resumes it.
 *
 * <p>Executes a single deployment task; before the call the task row has already been set to running/started_at
 * by the service. One instance runs one task on the calling thread (not a Spring bean).
 *
 * @since 2026-12-18
 */
public class DeployRunner {
    private static final Logger LOG = LoggerFactory.getLogger(DeployRunner.class);

    private static final String TASK_TABLE = DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF.tableName();

    private static final String LOG_TABLE = DeploymentModels.DEPLOYMENT_LOG_TABLE_DEF.tableName();

    private static final String JSON_PREFIX = "@@DEPLOY_JSON@@";

    private static final Pattern ANSI_RE = Pattern.compile("\u001b\\[[0-9;]*m");

    /** Per-line log truncation length (same as the table column length). */
    private static final int LINE_MAX_CHARS = 2048;

    /** Log persistence throttling: flush when the batch size or the interval is reached, whichever first. */
    private static final int LOG_FLUSH_BATCH = 200;

    /** Number of trailing raw log lines kept for the error summary fallback. */
    private static final int LOG_TAIL_SIZE = 5;

    /** Capacity of the reader-to-pump line queue (the reader blocks when the pump lags behind). */
    private static final int LINE_QUEUE_CAPACITY = 10_000;

    /** End-of-stream sentinel (Python puts {@code b""} on the queue). */
    private static final byte[] EOF = new byte[0];

    private static final ObjectMapper MAPPER = JsonMapper.builder()
        .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    private final DbHandler handler;

    private final String deploymentId;

    private final String namespace;

    private final String envContent;

    private final Integer waitTimeoutSecs;

    private final String action;

    private final Settings settings;

    private final Toolkit toolkit;

    private final Clock clock;

    private final Path workDir;

    private Timing timing = Timing.DEFAULT;

    private String phase = "validate";

    private final Map<String, String> phaseStates = new LinkedHashMap<>();

    private final Map<String, Map<String, Object>> components = new LinkedHashMap<>();

    private String currentComponent;

    private String failMessage;

    // Log buffer (stops writing once over the limit and appends a truncation marker).
    private List<LogEntry> logBuffer = new ArrayList<>();

    private int logSeq;

    private long logLinesWritten;

    private long logBytesWritten;

    private boolean isLogTruncated;

    private final List<String> logTail = new ArrayList<>();

    private double lastPersist = Double.NEGATIVE_INFINITY;

    private double lastHeartbeat = Double.NEGATIVE_INFINITY;

    private double lastCancelCheck = Double.NEGATIVE_INFINITY;

    private double lastLogFlush = Double.NEGATIVE_INFINITY;

    private boolean isDirty;

    private boolean isCancelSeen;

    private boolean isTimedOut;

    private Map<String, Object> summary;

    /**
     * Creates a runner for one task.
     *
     * @param handler DB handler
     * @param task task row (needs {@code deployment_id} and {@code namespace})
     * @param envContent content of the {@code .env.custom} file
     * @param waitTimeoutSecs optional {@code WAIT_TIMEOUT_SECS} for deploy.sh (null or 0 = not set)
     * @param action {@code "down"} to undeploy, anything else deploys ({@code "up"})
     * @param deps settings, toolkit and clock
     */
    public DeployRunner(DbHandler handler, Map<String, ?> task, String envContent, Integer waitTimeoutSecs,
        String action, Deps deps) {
        this.handler = handler;
        this.deploymentId = String.valueOf(task.get("deployment_id"));
        this.namespace = String.valueOf(task.get("namespace"));
        this.envContent = envContent;
        this.waitTimeoutSecs = waitTimeoutSecs;
        this.action = "down".equals(action) ? "down" : "up";
        this.settings = deps.settings();
        this.toolkit = deps.toolkit();
        this.clock = deps.clock();
        try {
            this.workDir = Files.createTempDirectory("deploy-" + deploymentId + "-");
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot create deployment work dir", exc);
        }
    }

    /**
     * Creates a runner with the system UTC clock.
     *
     * @param handler DB handler
     * @param task task row
     * @param envContent content of the {@code .env.custom} file
     * @param waitTimeoutSecs optional wait timeout
     * @param action {@code "up"} or {@code "down"}
     * @param settings application settings
     * @param toolkit deploy tool locator
     */
    public DeployRunner(DbHandler handler, Map<String, ?> task, String envContent, Integer waitTimeoutSecs,
        String action, Settings settings, Toolkit toolkit) {
        this(handler, task, envContent, waitTimeoutSecs, action, new Deps(settings, toolkit, Clock.systemUTC()));
    }

    /**
     * Collaborators of a runner.
     *
     * @param settings application settings
     * @param toolkit deploy tool locator ({@code resolve_tool_dir})
     * @param clock clock for persisted timestamps
     */
    public record Deps(Settings settings, Toolkit toolkit, Clock clock) {
    }

    /**
     * Intervals of the pump loop (Python module constants {@code _PUMP_TICK}, {@code _CANCEL_CHECK_INTERVAL},
     * ...). Only tests change them, as the Python tests monkeypatch the module constants.
     *
     * @param pumpTick idle wake-up interval of the pump loop (seconds)
     * @param cancelCheckInterval cancellation check interval (seconds)
     * @param heartbeatInterval heartbeat interval (seconds)
     * @param progressPersistInterval minimum interval between progress persists (seconds)
     * @param logFlushInterval log flush interval (seconds)
     * @param killGraceSeconds grace after SIGTERM before SIGKILL (seconds)
     * @param minTaskBudgetSeconds lower bound of the task budget (seconds; guards against a misconfigured tiny
     *     value timing out at once)
     */
    record Timing(double pumpTick, double cancelCheckInterval, double heartbeatInterval,
        double progressPersistInterval, double logFlushInterval, double killGraceSeconds, int minTaskBudgetSeconds) {
        /** Production values of runner.py. */
        static final Timing DEFAULT = new Timing(1.0, 3.0, 10.0, 2.0, 2.0, 30.0, 60);
    }

    /**
     * Overrides the loop intervals (tests only).
     *
     * @param newTiming intervals
     * @return this runner
     */
    DeployRunner withTiming(Timing newTiming) {
        this.timing = newTiming;
        return this;
    }

    /** One buffered log line. */
    private record LogEntry(int seq, String content) {
    }

    /** The OpenShift deployment credential token is unreadable. */
    private static final class TokenMissingError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TokenMissingError(String message) {
            super(message);
        }
    }

    // ---------- public result ----------

    /**
     * Current progress snapshot.
     *
     * @return {@code {phases, components, current}}
     */
    public Map<String, Object> progressSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("phases", new LinkedHashMap<>(phaseStates));
        Map<String, Object> comps = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : components.entrySet()) {
            comps.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        snapshot.put("components", comps);
        snapshot.put("current", currentComponent);
        return snapshot;
    }

    // ---------- main flow ----------

    /**
     * Runs the subprocess to completion and persists the final state.
     *
     * @return {@code {status, exit_code, error_summary}}
     * @throws CancellationException when the calling thread is interrupted (Python task cancellation)
     */
    public Map<String, Object> run() {
        Integer exitCode = null;
        try {
            exitCode = execute();
        } catch (TokenMissingError exc) {
            exitCode = -1;
            failMessage = exc.getMessage();
        } catch (FileNotFoundException exc) {
            exitCode = -1;
            failMessage = "部署工具不可用: " + exc.getMessage();
        } catch (NoSuchFileException exc) {
            exitCode = -1;
            failMessage = "部署工具不可用: [Errno 2] No such file or directory: '" + exc.getFile() + "'";
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            CancellationException cancelled = new CancellationException("deployment runner interrupted");
            cancelled.initCause(exc);
            throw cancelled;
        } catch (IOException | RuntimeException exc) {
            // Mirrors Python `except Exception`: any execution error marks the task failed.
            exitCode = -1;
            // str(exc) of a message-less Python exception is "", never "null".
            failMessage = "部署执行异常: " + Objects.toString(exc.getMessage(), "");
            LOG.warn("deployment_runner_error deployment_id={} error={}", deploymentId, exc.getMessage());
        } finally {
            flushLogs(true);
            deleteRecursively(workDir);
        }

        String[] outcome = finalStatus(exitCode);
        String status = outcome[0];
        String errorSummary = outcome[1];
        isDirty = false;
        Map<String, Object> finalProgress = progressSnapshot();
        finalProgress.put("log_truncated", isLogTruncated);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("status", status);
        patch.put("exit_code", exitCode);
        patch.put("error_summary", errorSummary);
        patch.put("phase", "success".equals(status) ? "finished" : phase);
        patch.put("progress", finalProgress);
        patch.put("finished_at", utcNow());
        patch.put("heartbeat_at", utcNow());
        persist(patch);
        LOG.info("deployment_finished deployment_id={} status={} exit_code={}", deploymentId, status, exitCode);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("exit_code", exitCode);
        result.put("error_summary", errorSummary);
        return result;
    }

    private int execute() throws IOException, InterruptedException {
        Path toolDir = toolkit.resolveToolDir();
        Path confDir = workDir.resolve("conf");
        Path tmpDir = workDir.resolve("tmp");
        Files.createDirectories(confDir);
        Files.createDirectories(tmpDir);
        Path envFile = workDir.resolve(".env.custom");
        Files.writeString(envFile, envContent, StandardCharsets.UTF_8);

        Map<String, String> subEnv = new LinkedHashMap<>(System.getenv());
        subEnv.put("DEPLOY_ENV_FILE", envFile.toString());
        subEnv.put("DEPLOY_CONF_DIR", confDir.toString());
        subEnv.put("DEPLOY_TMP_DIR", tmpDir.toString());
        subEnv.put("DEPLOY_JSON_PROGRESS", "1");
        String kubeconfig = stripped(settings.deployKubeconfig());
        if (!kubeconfig.isEmpty()) {
            subEnv.put("KUBECONFIG", kubeconfig);
        }
        if (waitTimeoutSecs != null && waitTimeoutSecs != 0) {
            subEnv.put("WAIT_TIMEOUT_SECS", String.valueOf(waitTimeoutSecs.intValue()));
        }

        double deadline = monotonic()
            + Math.max(timing.minTaskBudgetSeconds(), settings.deployTaskTimeoutSeconds());
        String clusterType = settings.deployClusterType();
        clusterType = (clusterType == null || clusterType.isEmpty() ? "k8s" : clusterType).strip();
        if ("openshift".equalsIgnoreCase(clusterType)) {
            // The token only goes into the subprocess environment (the TOKEN override chain of kubectl.sh) and is
            // never written into .env.custom, so the credential does not end up in the task env snapshot/logs/DB.
            String tokenPath = stripped(settings.deployToken());
            String token = tokenPath.isEmpty() ? "" : Files.readString(Path.of(tokenPath), StandardCharsets.UTF_8)
                .strip();
            if (token.isEmpty()) {
                throw new TokenMissingError("部署凭证 token 文件缺失或为空: "
                    + (tokenPath.isEmpty() ? "（未配置 MANAGER_DEPLOY_TOKEN）" : tokenPath));
            }
            subEnv.put("TOKEN", token);
        }
        if (!Files.isRegularFile(toolDir.resolve("deploy.sh"))) {
            throw new FileNotFoundException(toolDir + "/deploy.sh");
        }
        if ("down".equals(action)) {
            // down does not render and consumes the existing manifests under conf/ directly. This task's work_dir
            // is a new directory, so per the deploy.sh convention first fill in the manifests with
            // `up --render-only`, then run the reverse-order uninstall; both steps share the same work_dir
            // (env/conf isolation).
            int code = exec(toolDir, subEnv, List.of("-n", namespace, "up", "--render-only"), deadline);
            if (code == 0) {
                code = exec(toolDir, subEnv, List.of("-n", namespace, "down"), deadline);
            }
            return code;
        }
        return exec(toolDir, subEnv, List.of("-n", namespace, "up"), deadline);
    }

    /** Starts one deploy.sh subprocess, pumps its output and returns the exit code. */
    private int exec(Path toolDir, Map<String, String> subEnv, List<String> args, double deadline)
        throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("bash");
        command.add("deploy.sh");
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command)
            .directory(toolDir.toFile())
            .redirectErrorStream(true)
            .redirectInput(ProcessBuilder.Redirect.INHERIT);
        builder.environment().clear();
        builder.environment().putAll(subEnv);
        Process proc;
        try {
            proc = builder.start();
        } catch (IOException exc) {
            // asyncio.create_subprocess_exec raises FileNotFoundError when bash is missing (errno 2), which run()
            // reports as an unavailable tool; any other start failure stays a generic execution error.
            String message = exc.getMessage() == null ? "" : exc.getMessage();
            if (message.contains("error=2,")) {
                NoSuchFileException missing = new NoSuchFileException("bash");
                missing.initCause(exc);
                throw missing;
            }
            throw exc;
        }
        return pump(proc, deadline);
    }

    // ---------- output pump and periodic duties ----------

    /** Pumps the subprocess output line by line; idle gaps run cancel check/heartbeat/log flush/timeout. */
    private int pump(Process proc, double deadline) throws InterruptedException {
        BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(LINE_QUEUE_CAPACITY);
        Thread reader = new Thread(() -> readLines(proc.getInputStream(), queue),
            "deploy-reader-" + deploymentId);
        reader.setDaemon(true);
        reader.setUncaughtExceptionHandler((t, e) ->
            LOG.warn("deployment_reader_crashed deployment_id={} error={}", deploymentId, e.toString()));
        reader.start();
        try {
            while (true) {
                byte[] line = queue.poll((long) (timing.pumpTick() * 1000), TimeUnit.MILLISECONDS);
                if (line != null) {
                    if (line.length == 0) {
                        break;
                    }
                    consumeLine(new String(line, StandardCharsets.UTF_8));
                }
                double now = monotonic();
                if (now - lastCancelCheck >= timing.cancelCheckInterval()) {
                    lastCancelCheck = now;
                    checkCancel(proc);
                }
                if (now > deadline && proc.isAlive() && !isTimedOut) {
                    isTimedOut = true;
                    if (failMessage == null || failMessage.isEmpty()) {
                        failMessage = "任务超时（>" + settings.deployTaskTimeoutSeconds() + "s）被终止";
                    }
                    terminate(proc);
                }
                if (isDirty && now - lastPersist >= timing.progressPersistInterval()) {
                    persist(new LinkedHashMap<>());
                }
                if (now - lastHeartbeat >= timing.heartbeatInterval()) {
                    lastHeartbeat = now;
                    Map<String, Object> heartbeat = new LinkedHashMap<>();
                    heartbeat.put("heartbeat_at", utcNow());
                    persist(heartbeat);
                }
                flushLogs(false);
            }
            return proc.waitFor();
        } catch (InterruptedException exc) {
            // Do not leave an unread child behind when the runner itself is cancelled.
            killTree(proc, true);
            throw exc;
        } finally {
            reader.interrupt();
        }
    }

    /** Reader thread body: splits raw bytes on '\n' (keeping it) like {@code StreamReader.readline()}. */
    private void readLines(InputStream stream, BlockingQueue<byte[]> queue) {
        try (InputStream in = new BufferedInputStream(stream)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int value = in.read();
            while (value != -1) {
                buf.write(value);
                if (value == '\n') {
                    queue.put(buf.toByteArray());
                    buf.reset();
                }
                value = in.read();
            }
            if (buf.size() > 0) {
                queue.put(buf.toByteArray());
            }
            queue.put(EOF);
        } catch (IOException exc) {
            LOG.warn("deployment_reader_error deployment_id={} error={}", deploymentId, exc.getMessage());
            if (!queue.offer(EOF)) {
                LOG.warn("deployment_reader_eof_dropped deployment_id={}", deploymentId);
            }
        } catch (InterruptedException exc) {
            // The pump cancelled the reader (Python reader.cancel()).
            Thread.currentThread().interrupt();
        }
    }

    private void consumeLine(String raw) {
        String text = rstripNewlines(raw);
        if (text.startsWith(JSON_PREFIX)) {
            Object payload;
            try {
                payload = MAPPER.readValue(text.substring(JSON_PREFIX.length()), Object.class);
            } catch (JsonProcessingException exc) {
                appendLog(text);
                return;
            }
            if (!(payload instanceof Map)) {
                // Python calls event.get(...) on the payload and fails with AttributeError for non-objects.
                String type = pythonTypeName(payload);
                throw new IllegalStateException("'" + type + "' object has no attribute 'get'");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> event = (Map<String, Object>) payload;
            consumeEvent(event);
            return;
        }
        appendLog(text);
    }

    private void consumeEvent(Map<String, Object> event) {
        String kind = EnvBuilder.pyStr(event.getOrDefault("event", ""));
        String state = EnvBuilder.pyStr(event.getOrDefault("state", ""));
        if ("phase".equals(kind)) {
            String phaseName = EnvBuilder.pyStr(event.getOrDefault("phase", ""));
            if (!phaseName.isEmpty()) {
                phase = phaseName;
                if (!state.isEmpty()) {
                    phaseStates.put(phaseName, state);
                }
            }
            if ("fail".equals(state) && EnvBuilder.truthy(event.get("message"))) {
                failMessage = EnvBuilder.pyStr(event.get("message"));
            }
        } else if ("component".equals(kind)) {
            String name = EnvBuilder.pyStr(event.getOrDefault("component", ""));
            if (!name.isEmpty()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("state", state);
                entry.put("index", intOrZero(event.getOrDefault("index", 0)));
                entry.put("total", intOrZero(event.getOrDefault("total", 0)));
                if (EnvBuilder.truthy(event.get("message"))) {
                    entry.put("message", EnvBuilder.pyStr(event.get("message")));
                }
                components.put(name, entry);
                if ("start".equals(state)) {
                    currentComponent = name;
                } else if ("ok".equals(state)) {
                    currentComponent = null;
                } else {
                    LOG.trace("deployment_component_state deployment_id={} component={} state={}",
                        deploymentId, name, state);
                }
            }
            if ("fail".equals(state) && EnvBuilder.truthy(event.get("message"))) {
                failMessage = EnvBuilder.pyStr(event.get("message"));
            }
        } else if ("summary".equals(kind)) {
            summary = event;
        } else {
            LOG.trace("deployment_unknown_event deployment_id={} event={}", deploymentId, kind);
        }
        isDirty = true;
    }

    /** Python {@code type(payload).__name__} of a decoded JSON value (for the AttributeError message). */
    private static String pythonTypeName(Object payload) {
        if (payload == null) {
            return "NoneType";
        }
        if (payload instanceof List) {
            return "list";
        }
        if (payload instanceof String) {
            return "str";
        }
        if (payload instanceof Boolean) {
            return "bool";
        }
        if (payload instanceof Float || payload instanceof Double) {
            return "float";
        }
        if (payload instanceof Number) {
            return "int";
        }
        return payload.getClass().getSimpleName();
    }

    /** Python {@code int(value or 0)}. */
    private static int intOrZero(Object value) {
        if (!EnvBuilder.truthy(value)) {
            return 0;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return EnvBuilder.pyInt(value);
    }

    // ---------- cancellation / timeout termination ----------

    private void checkCancel(Process proc) throws InterruptedException {
        if (isCancelSeen || !proc.isAlive()) {
            return;
        }
        Optional<Map<String, Object>> row;
        try {
            row = handler.get(TASK_TABLE, Map.of("deployment_id", deploymentId));
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception: return`: a failed lookup just skips this check.
            LOG.debug("deployment_cancel_check_failed deployment_id={} error={}", deploymentId, exc.getMessage());
            return;
        }
        if (row.isPresent() && EnvBuilder.truthy(row.get().get("cancel_requested"))) {
            isCancelSeen = true;
            failMessage = null;
            LOG.info("deployment_cancelling deployment_id={}", deploymentId);
            terminate(proc);
        }
    }

    /** SIGTERM the process tree, SIGKILL after the grace period. */
    private void terminate(Process proc) throws InterruptedException {
        if (!proc.isAlive()) {
            return;
        }
        killTree(proc, false);
        boolean hasExited = proc.waitFor((long) (timing.killGraceSeconds() * 1000), TimeUnit.MILLISECONDS);
        if (!hasExited) {
            killTree(proc, true);
        }
    }

    /** Signals the process and all of its descendants (stand-in for {@code os.killpg}). */
    private static void killTree(Process proc, boolean isForcible) {
        List<ProcessHandle> handles;
        try (Stream<ProcessHandle> descendants = proc.descendants()) {
            handles = descendants.collect(Collectors.toList());
        }
        handles.add(proc.toHandle());
        for (ProcessHandle handle : handles) {
            if (isForcible) {
                handle.destroyForcibly();
            } else {
                handle.destroy();
            }
        }
    }

    // ---------- log buffer ----------

    private void appendLog(String text) {
        // The tail is kept even after truncation (the error_summary fallback needs it).
        logTail.add(text);
        if (logTail.size() > LOG_TAIL_SIZE) {
            logTail.remove(0);
        }
        if (isLogTruncated) {
            return;
        }
        String clean = truncateCodePoints(ANSI_RE.matcher(text).replaceAll(""), LINE_MAX_CHARS);
        long bufferedBytes = logBytesWritten;
        for (LogEntry entry : logBuffer) {
            bufferedBytes += pyLen(entry.content());
        }
        if (logLinesWritten + logBuffer.size() >= settings.deployLogMaxLines()
            || bufferedBytes + pyLen(clean) >= settings.deployLogMaxBytes()) {
            isLogTruncated = true;
            logSeq += 1;
            logBuffer.add(new LogEntry(logSeq, "... 日志超出落库上限（" + settings.deployLogMaxLines() + " 行 / "
                + settings.deployLogMaxBytes() + " 字节），已截断 ..."));
            return;
        }
        logSeq += 1;
        logBuffer.add(new LogEntry(logSeq, clean));
    }

    private void flushLogs(boolean isForced) {
        if (logBuffer.isEmpty()) {
            return;
        }
        if (!isForced && logBuffer.size() < LOG_FLUSH_BATCH
            && monotonic() - lastLogFlush < timing.logFlushInterval()) {
            return;
        }
        lastLogFlush = monotonic();
        List<LogEntry> batch = logBuffer;
        logBuffer = new ArrayList<>();
        OffsetDateTime now = utcNow();
        try {
            for (LogEntry entry : batch) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("deployment_id", deploymentId);
                row.put("seq", entry.seq());
                row.put("content", entry.content());
                row.put("created_at", now);
                handler.create(LOG_TABLE, row);
            }
            logLinesWritten += batch.size();
            for (LogEntry entry : batch) {
                logBytesWritten += pyLen(entry.content());
            }
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: losing a log batch must not fail the deployment.
            LOG.warn("deployment_log_flush_failed deployment_id={} error={}", deploymentId, exc.getMessage());
        }
    }

    // ---------- task row persistence ----------

    private void persist(Map<String, Object> patch) {
        lastPersist = monotonic();
        Map<String, Object> data = new LinkedHashMap<>(patch);
        data.put("updated_at", utcNow());
        if (!data.containsKey("progress") && isDirty) {
            isDirty = false;
            data.put("progress", progressSnapshot());
            data.put("phase", phase);
        }
        try {
            handler.update(TASK_TABLE, Map.of("deployment_id", deploymentId), data);
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: a failed persist is retried by the next periodic persist.
            LOG.warn("deployment_persist_failed deployment_id={} error={}", deploymentId, exc.getMessage());
        }
    }

    // ---------- final status ----------

    private String[] finalStatus(Integer exitCode) {
        if (isCancelSeen) {
            return new String[] {"cancelled", null};
        }
        if (exitCode != null && exitCode == 0 && !isTimedOut) {
            return new String[] {"success", null};
        }
        if (failMessage != null && !failMessage.isEmpty()) {
            return new String[] {"failed", failMessage};
        }
        // No structured fail event (bash-level failure: missing dependency / syntax error / exit 127 ...) ->
        // fall back to the tail of the log.
        String tail = ANSI_RE.matcher(String.join(" | ", logTail)).replaceAll("").strip();
        String truncated = truncateCodePoints(tail, 500);
        return new String[] {"failed",
            truncated.isEmpty() ? "deploy.sh 退出码 " + EnvBuilder.pyStr(exitCode) : truncated};
    }

    // ---------- helpers ----------

    /**
     * Last {@code summary} event seen (kept for parity; Python stores it without reading it).
     *
     * @return the summary event, empty when none was emitted
     */
    Optional<Map<String, Object>> summary() {
        return Optional.ofNullable(summary);
    }

    private OffsetDateTime utcNow() {
        return OffsetDateTime.now(clock);
    }

    /** Monotonic seconds ({@code time.monotonic()}). */
    private static double monotonic() {
        return System.nanoTime() / 1_000_000_000.0;
    }

    private static String stripped(String value) {
        return value == null ? "" : value.strip();
    }

    private static String rstripNewlines(String raw) {
        int end = raw.length();
        while (end > 0 && (raw.charAt(end - 1) == '\n' || raw.charAt(end - 1) == '\r')) {
            end--;
        }
        return raw.substring(0, end);
    }

    /** Python {@code len(str)}: number of code points. */
    private static long pyLen(String text) {
        return text.codePointCount(0, text.length());
    }

    /** Python {@code text[:limit]} on code points. */
    private static String truncateCodePoints(String text, int limit) {
        if (text.codePointCount(0, text.length()) <= limit) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }

    /** {@code shutil.rmtree(path, ignore_errors=True)}. */
    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        } catch (IOException | UncheckedIOException exc) {
            LOG.debug("deployment_workdir_walk_failed path={} error={}", root, exc.getMessage());
            return;
        }
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException exc) {
                // ignore_errors=True: leftovers in the temp dir are harmless.
                LOG.debug("deployment_workdir_delete_failed path={} error={}", path, exc.getMessage());
            }
        }
    }
}
