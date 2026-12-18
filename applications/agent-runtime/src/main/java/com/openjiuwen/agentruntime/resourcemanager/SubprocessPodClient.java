/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.DeployFailed;

/**
 * Port of agent_runtime/resource_manager/subprocess_client.py.
 *
 * <p>Process-level Pod implementation of the Resource Manager ({@code AGENT_RUNTIME_DEPLOY_MODE=subprocess}):
 * launches AgentServer as a local child process.
 *
 * <p>Lightweight single-host form (jiuwenswarm-ee-lite): no K8s dependency; the container-shaped pod_spec is
 * translated into a child-process command plus environment variables. It fully implements the
 * {@link K8sPodClient} contract for the upper layers (RM orchestrator/sweeper) with semantics aligned word for
 * word with K8s:
 * <ul>
 *   <li>{@code deploy(pod_spec)}: allocate a free local port for each declared port, then build the env with the
 *   template env as the base and the process overrides on top (port env mapping, a private workspace; template env
 *   values support {@code ${VAR}} references expanded from the runtime process's own environment at deploy time,
 *   so the pod_spec snapshot need not hard-code absolute paths that depend on the install location), then start
 *   the process (log to file), wait for TCP readiness and return
 *   {@code PodDeployInfo(pod_ip=127.0.0.1, published_port=<actual SSE port>)}. When the process was created but
 *   never became ready, it is not swallowed: a {@link DeployFailed} carrying pod_id/namespace is raised so the
 *   upper layer's orphan cleanup deletes it (same as the K8s "fail_after_create leaves the physical Pod"
 *   semantics).</li>
 *   <li>{@code delete()}: terminate the process tree (Windows {@code taskkill /F /T}; POSIX SIGTERM then SIGKILL
 *   to the process group created through {@code setsid}, or to the process tree where no {@code setsid} binary
 *   exists, see {@link ProcessGroups}), idempotent (NotFound is safe).</li>
 *   <li>{@code get_pod/list_pods}: process alive = Running/Ready (used by sweeper patrol/watch/reconcile).</li>
 * </ul>
 *
 * <p>The launch approach follows the mature implementation of
 * {@code management.session.process_service_handler.ProcessServiceHandler} (bootstrap env allow-list, new process
 * group, taskkill/killpg). Differences: ports are allocated dynamically instead of being declared by the template
 * (multiple instances per host), and every Pod gets its own workspace ({@code JIUWENSWARM_DATA_DIR}/{@code HOME}
 * isolation, so GatewayLock and config files do not collide).
 *
 * <p>Environment variables (all have defaults):
 * <ul>
 *   <li>{@code AGENT_RUNTIME_SUBPROCESS_PYTHON}: python executable (Python default {@code sys.executable}; the Java
 *   port defaults to {@code python} on Windows and {@code python3} elsewhere)</li>
 *   <li>{@code AGENT_RUNTIME_SUBPROCESS_MODULE}: launch module (default
 *   {@code jiuwenswarm.server.app_agentserver})</li>
 *   <li>{@code AGENT_RUNTIME_SUBPROCESS_LAUNCHER_SCRIPT}: launcher script path (takes precedence over the module)</li>
 *   <li>{@code AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP}: port-name to env-var mapping JSON (default
 *   {@code {"sse": "AGENT_HTTP_PORT", "ws": "AGENT_SERVER_PORT"}}: the SSE/HTTP door and the WS door each get their
 *   own free port; mapping targets are always allocated whether or not the template declares them, so several
 *   processes never collide on default ports)</li>
 *   <li>{@code AGENT_RUNTIME_SUBPROCESS_DATA_ROOT}: per-Pod workspace root (default {@code ./agentserver_pods})</li>
 *   <li>{@code AGENT_RUNTIME_SUBPROCESS_READY_TIMEOUT}: TCP readiness timeout in seconds (default 120)</li>
 * </ul>
 *
 * <p>The template command/args are the container image entrypoint (no image semantics on this host) and are not
 * translated; the launch command is fixed by the three variables above. Image/mount/resource/quota and other
 * K8s-only fields are ignored.
 *
 * <p>Not a Spring bean by itself: like Python {@code main.py}, the application wiring instantiates it with the
 * configured default namespace when {@code deploy_mode == "subprocess"}. Thread-safe: the Pod book is guarded by a
 * lock, and blocking work (readiness wait, termination) runs outside the lock.
 */
public class SubprocessPodClient extends K8sPodClient {

    /** Deploy TCP readiness timeout in seconds. */
    public static final double DEFAULT_READY_TIMEOUT = 120.0;

    /** Readiness polling interval in seconds. */
    public static final double DEFAULT_READY_POLL_INTERVAL = 0.5;

    /** Default AgentServer launch module. */
    public static final String DEFAULT_MODULE = "jiuwenswarm.server.app_agentserver";

    /** Default port-name to env-var mapping. */
    public static final Map<String, String> DEFAULT_PORT_ENV_MAP = defaultPortEnvMap();

    /**
     * Bootstrap environment allow-list (same origin as the management ProcessServiceHandler): the gateway's
     * business environment is not inherited; only the system variables needed to start a Python child are kept.
     */
    public static final List<String> SUBPROCESS_BOOTSTRAP_KEYS = List.of(
            "PATH",
            "SYSTEMROOT",
            "WINDIR",
            "COMSPEC",
            "TEMP",
            "TMP",
            "PYTHONHOME",
            "VIRTUAL_ENV",
            "PATHEXT",
            "PROCESSOR_ARCHITECTURE");

    /**
     * {@code ${VAR}} references in template env values (semantics aligned with K8s {@code $(VAR)}: env values only,
     * not recursive, command/args are not expanded). The pod_spec is a static snapshot pushed by the management
     * plane; in a single-host deployment values that "depend on the install location" (such as the sqlite path
     * shared with the gateway) should not be hard-coded as absolute paths in config: the launcher injects the
     * absolute value into the runtime process env, the template writes a {@code ${VAR}} placeholder and it is
     * expanded here at deploy time. The expansion source is the runtime process's own environment (including the
     * spec env injected by the launcher); unresolvable references are kept literally with a WARNING, so the
     * problem is visible in pod logs/env checks instead of silently yielding a literal path.
     */
    public static final Pattern ENV_REF_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}");

    private static final Logger LOG = LoggerFactory.getLogger(SubprocessPodClient.class);

    private static final String SUFFIX_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    private static final int DEFAULT_SUFFIX_LENGTH = 8;

    /** Connect timeout of one readiness probe (Python {@code asyncio.wait_for(..., timeout=2.0)}). */
    private static final int READY_CONNECT_TIMEOUT_MILLIS = 2000;

    private static final Set<String> FALSE_WORDS = Set.of("false", "0", "off", "no");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Environment environment;

    private final String host;

    private final double readyTimeout;

    private final double readyPollInterval;

    private final Path dataRoot;

    private final Clock clock;

    /** {@code setsid}/{@code kill} support (Python {@code preexec_fn=os.setsid} and {@code os.killpg}). */
    private final ProcessGroups processGroups;

    /** (namespace, pod_id) to book, insertion ordered like the Python dict. */
    private final Map<PodKey, Proc> pods = new LinkedHashMap<>();

    private final ReentrantLock podsLock = new ReentrantLock();

    /**
     * Creates a client with the Python defaults ({@code host="127.0.0.1"}, ready timeout from the environment,
     * poll interval 0.5 s).
     *
     * @param environment Spring environment (process env plus {@code .env}), the Python {@code os.environ}
     * @param defaultNamespace namespace used when the pod_spec names none
     */
    public SubprocessPodClient(Environment environment, String defaultNamespace) {
        this(environment, new Options(defaultNamespace, "127.0.0.1", null, DEFAULT_READY_POLL_INTERVAL),
                Clock.systemUTC());
    }

    /**
     * Creates a client.
     *
     * @param environment Spring environment (process env plus {@code .env}), the Python {@code os.environ}
     * @param options constructor keyword arguments of the Python class
     * @param clock clock used for the book's {@code created_at}
     */
    public SubprocessPodClient(Environment environment, Options options, Clock clock) {
        this(environment, options, clock, ProcessGroups.detect());
    }

    /**
     * Creates a client with explicit process-group support (tests inject {@code setsid}/{@code kill} stand-ins).
     *
     * @param environment Spring environment (process env plus {@code .env}), the Python {@code os.environ}
     * @param options constructor keyword arguments of the Python class
     * @param clock clock used for the book's {@code created_at}
     * @param processGroups process-group support used to start and terminate children
     */
    SubprocessPodClient(Environment environment, Options options, Clock clock, ProcessGroups processGroups) {
        this.processGroups = processGroups;
        this.environment = environment;
        this.defaultNamespace = options.defaultNamespace();
        this.host = options.host();
        if (options.readyTimeout() != null) {
            this.readyTimeout = options.readyTimeout();
        } else {
            String raw = environment.getProperty("AGENT_RUNTIME_SUBPROCESS_READY_TIMEOUT");
            this.readyTimeout = isNullOrEmpty(raw) ? DEFAULT_READY_TIMEOUT : Double.parseDouble(raw.trim());
        }
        this.readyPollInterval = options.readyPollInterval();
        String root = environment.getProperty("AGENT_RUNTIME_SUBPROCESS_DATA_ROOT");
        this.dataRoot = resolvePath(Path.of(isNullOrEmpty(root) ? "./agentserver_pods" : root));
        this.clock = clock;
    }

    /**
     * Python keyword arguments of {@code SubprocessPodClient.__init__}.
     *
     * <p>Port of agent_runtime/resource_manager/subprocess_client.py {@code SubprocessPodClient.__init__} kwargs.
     *
     * @param defaultNamespace namespace used when the pod_spec names none (Python default {@code "default"})
     * @param host host the processes bind to and that is reported as pod_ip (Python default {@code "127.0.0.1"})
     * @param readyTimeout readiness timeout in seconds, {@code null} to read
     *     {@code AGENT_RUNTIME_SUBPROCESS_READY_TIMEOUT} (default 120)
     * @param readyPollInterval readiness poll interval in seconds (Python default 0.5)
     */
    public record Options(String defaultNamespace, String host, Double readyTimeout, double readyPollInterval) {

        /**
         * Python defaults for everything.
         *
         * @return default options
         */
        public static Options defaults() {
            return new Options("default", "127.0.0.1", null, DEFAULT_READY_POLL_INTERVAL);
        }
    }

    /**
     * Result of {@link #buildEnv}: the child-process env and the actual SSE port.
     *
     * <p>Port of agent_runtime/resource_manager/subprocess_client.py {@code SubprocessPodClient.build_env} return
     * tuple.
     *
     * @param env child-process environment
     * @param ssePort actual SSE port
     */
    public record BuiltEnv(Map<String, String> env, int ssePort) {
    }

    /**
     * Book key {@code (namespace, pod_id)}.
     *
     * <p>Port of agent_runtime/resource_manager/subprocess_client.py {@code _pods} tuple key.
     *
     * @param namespace namespace
     * @param podId Pod id
     */
    private record PodKey(String namespace, String podId) {
    }

    // -------------------------------------------------------------- Accessors

    /**
     * Host reported as pod_ip.
     *
     * @return host
     */
    public String host() {
        return host;
    }

    /**
     * Readiness timeout in seconds.
     *
     * @return timeout
     */
    public double readyTimeout() {
        return readyTimeout;
    }

    /**
     * Readiness poll interval in seconds.
     *
     * @return poll interval
     */
    public double readyPollInterval() {
        return readyPollInterval;
    }

    /**
     * Resolved per-Pod workspace root.
     *
     * @return data root
     */
    public Path dataRoot() {
        return dataRoot;
    }

    // -------------------------------------------------------------- Lifecycle

    /** Creates the data root. */
    @Override
    public void start() {
        try {
            Files.createDirectories(dataRoot);
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot create subprocess data root " + dataRoot, exc);
        }
    }

    /** Deletes (terminates) every booked Pod. */
    @Override
    public void close() {
        List<PodKey> keys;
        podsLock.lock();
        try {
            keys = new ArrayList<>(pods.keySet());
        } finally {
            podsLock.unlock();
        }
        for (PodKey key : keys) {
            delete(key.podId(), key.namespace());
        }
    }

    // -------------------------------------------------------------- K8sPodClient contract

    /**
     * Launches an AgentServer child process and waits for TCP readiness.
     *
     * @param podSpec pod spec ({@code Template.deploy_subset()} shape)
     * @return physical deploy information ({@code pod_ip} = host, {@code published_port} = actual SSE port)
     * @throws DeployFailed when the process was started but did not become ready; carries pod_id/namespace
     */
    @Override
    public PodDeployInfo deploy(Map<String, Object> podSpec) {
        Map<String, Object> norm = Containers.normalizePodSpec(new HashMap<>(podSpec));
        Map<String, Object> main = asStringMap(norm.get("main_container"))
                .filter(container -> isTruthy(container.get("image")))
                .orElseGet(Containers::defaultMainContainer);
        Object nsValue = podSpec.get("namespace");
        String namespace = isTruthy(nsValue) ? String.valueOf(nsValue) : defaultNamespace;
        String podId = "agentserver-" + randomSuffix(DEFAULT_SUFFIX_LENGTH);
        Path workspace = dataRoot.resolve("pods").resolve(podId).resolve("workspace");
        Path logFile = dataRoot.resolve("pods").resolve(podId).resolve("agent.log");
        try {
            Files.createDirectories(workspace);
            Files.createDirectories(logFile.getParent());
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot create workspace for pod " + podId, exc);
        }

        BuiltEnv built = buildEnv(main, workspace);
        Map<String, String> env = built.env();
        // POSIX: start the child as the leader of a new session (Python preexec_fn=os.setsid) so delete() can
        // signal its whole process group; without a setsid binary (macOS) the command runs unchanged.
        List<String> cmd = processGroups.wrap(buildCommand(env));

        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.environment().clear();
        builder.environment().putAll(env);
        builder.directory(workspace.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
        Process popen;
        try {
            popen = builder.start();
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot start agentserver subprocess for pod " + podId, exc);
        }

        Proc book = new Proc(popen,
                new Proc.Location(namespace, built.ssePort(), Containers.mainHealthPath(main), workspace, logFile),
                clock.millis() / 1000.0, processGroups);
        podsLock.lock();
        try {
            pods.put(new PodKey(namespace, podId), book);
        } finally {
            podsLock.unlock();
        }
        String module = environment.getProperty("AGENT_RUNTIME_SUBPROCESS_MODULE");
        LOG.info("process deploy: pod={} pid={} sse_port={} ws_port={} module={} workspace={} log={}",
                podId, popen.pid(), book.ssePort(), env.getOrDefault("AGENT_SERVER_PORT", "-"),
                isNullOrEmpty(module) ? DEFAULT_MODULE : module, workspace, logFile);
        try {
            waitUntilReady(book);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw notReady(podId, namespace, popen, exc);
        } catch (TimeoutException | IllegalStateException exc) {
            throw notReady(podId, namespace, popen, exc);
        }
        LOG.info("process deploy ready: pod={} pid={} sse_port={}", podId, popen.pid(), book.ssePort());
        return new PodDeployInfo(podId, namespace, host, "", "", book.ssePort());
    }

    /**
     * Same semantics as K8s "created but not Ready": the process stays in the book, and the exception carries
     * pod_id/namespace so the upper layer's orphan cleanup deletes it (it is not terminated here).
     */
    private DeployFailed notReady(String podId, String namespace, Process popen, Exception exc) {
        DeployFailed failure = new DeployFailed(
                "agentserver subprocess not ready within " + readyTimeout + "s: pod=" + podId + " error="
                        + Objects.toString(exc.getMessage(), ""),
                null, exc);
        failure.setPodId(podId);
        failure.setNamespace(namespace);
        LOG.warn("process deploy not ready: pod={} pid={} error={}", podId, popen.pid(),
                Objects.toString(exc.getMessage(), ""));
        return failure;
    }

    /**
     * Terminates the Pod's process tree; idempotent (unknown Pod is NotFound-safe).
     *
     * @param podId Pod id
     * @param namespace namespace
     * @return the Pod id
     */
    @Override
    public String delete(String podId, String namespace) {
        Proc book;
        podsLock.lock();
        try {
            book = pods.remove(new PodKey(namespace, podId));
        } finally {
            podsLock.unlock();
        }
        if (book == null) {
            // NotFound is safe (idempotent).
            return podId;
        }
        book.terminate();
        LOG.info("process delete done: pod={} pid={}", podId, book.pid());
        return podId;
    }

    /**
     * Returns the Pod view of a booked process.
     *
     * @param podId Pod id
     * @param namespace namespace
     * @return Pod view, empty when not booked
     */
    @Override
    public Optional<PodInfo> getPod(String podId, String namespace) {
        Proc book;
        podsLock.lock();
        try {
            book = pods.get(new PodKey(namespace, podId));
        } finally {
            podsLock.unlock();
        }
        if (book == null) {
            return Optional.empty();
        }
        return Optional.of(podInfo(podId, namespace, book));
    }

    /**
     * Lists booked Pods of a namespace; a selector other than this component's label yields an empty list.
     *
     * @param namespace namespace
     * @param labelSelector label selector
     * @return Pod views
     */
    @Override
    public List<PodInfo> listPods(String namespace, String labelSelector) {
        List<Map.Entry<PodKey, Proc>> snapshot;
        podsLock.lock();
        try {
            snapshot = new ArrayList<>(pods.entrySet());
        } finally {
            podsLock.unlock();
        }
        List<PodInfo> result = new ArrayList<>();
        for (Map.Entry<PodKey, Proc> entry : snapshot) {
            PodKey key = entry.getKey();
            if (key.namespace().equals(namespace) && matchesSelector(labelSelector)) {
                result.add(podInfo(key.podId(), key.namespace(), entry.getValue()));
            }
        }
        return result;
    }

    /**
     * The process form does not probe a half-dead SSE door: always healthy.
     *
     * <p>Process liveness is covered by the sweeper's dead-Pod scan through the {@code getPod} phase (the book
     * entry tracks process exit); the K8s "Running but SSE hangs" scenario does not apply to child processes, so
     * the HTTP probe is skipped.
     *
     * @param podId Pod id
     * @param namespace namespace
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path
     * @param timeout timeout in seconds
     * @return always {@code true}
     */
    @Override
    public boolean probePodHealth(String podId, String namespace, String podIp, int ssePort, String healthPath,
            double timeout) {
        return true;
    }

    // -------------------------------------------------------------- Internal

    private PodInfo podInfo(String podId, String namespace, Proc book) {
        boolean alive = book.alive();
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(Models.POD_LABEL_KEY, Models.POD_LABEL_VALUE);
        labels.put("app", podId);
        return new PodInfo(podId, namespace, alive ? "Running" : "Failed", alive, host, labels,
                alive ? "" : "exited code=" + book.exitCodeText());
    }

    /**
     * Template env as the base plus process overrides on top.
     *
     * @param main canonical main container
     * @param workspace the Pod's private workspace
     * @return child-process env and the actual SSE port
     */
    public BuiltEnv buildEnv(Map<String, Object> main, Path workspace) {
        Map<String, String> env = subprocessBootstrapEnv(environment::getProperty);
        Map<String, Object> templateEnv = asStringMap(main.get("env")).orElse(Map.of());
        for (Map.Entry<String, Object> entry : templateEnv.entrySet()) {
            if (entry.getValue() instanceof String value) {
                env.put(entry.getKey(), expandEnvRefs(value, environment::getProperty));
            }
        }
        Object unknownEnvFrom = main.get("env_from");
        if (isTruthy(unknownEnvFrom)) {
            // K8s Secret/ConfigMap envFrom has no local meaning: WARNING, not blocking.
            LOG.warn("env_from not supported in subprocess deploy mode, ignored: {}", unknownEnvFrom);
        }

        // Port allocation: every mapping target gets its own free port (whether or not the template declares a
        // port of that name, so several processes never collide on their default ports).
        Map<String, String> portEnvMap =
                readPortEnvMap(environment.getProperty("AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP"));
        Set<String> declared = declaredPortNames(main.get("ports"));
        int ssePort = 0;
        for (Map.Entry<String, String> entry : portEnvMap.entrySet()) {
            int port = pickFreePort();
            env.put(entry.getValue(), String.valueOf(port));
            if ("sse".equals(entry.getKey())) {
                ssePort = port;
            } else if (declared.contains(entry.getKey()) && ssePort == 0) {
                ssePort = port;
            }
        }
        if (ssePort == 0) {
            // A custom mapping does not cover sse: fall back to one AGENT_HTTP_PORT.
            ssePort = pickFreePort();
            env.putIfAbsent("AGENT_HTTP_PORT", String.valueOf(ssePort));
        }

        // Process-level overrides (must win over the template env):
        env.put("AGENT_SERVER_HOST", host);
        // A private workspace per Pod (multi-instance isolation on one host; prevents GatewayLock/config clashes).
        env.put("JIUWENSWARM_DATA_DIR", workspace.toString());
        env.putIfAbsent("JIUWENSWARM_HOME", workspace.toString());
        env.putIfAbsent("HOME", workspace.toString());
        if (Proc.isWindows()) {
            // Some third-party libraries on Windows resolve home through USERPROFILE (as ProcessServiceHandler).
            env.putIfAbsent("USERPROFILE", workspace.toString());
        }
        // The SSE/HTTP door is the gateway direct-connect contract (published_port): open it when the template
        // does not say so explicitly; warn when the template explicitly disables it (the gateway will not be able
        // to reach the Pod directly).
        env.putIfAbsent("AGENT_HTTP_ENABLED", "true");
        String httpEnabled = String.valueOf(templateEnv.getOrDefault("AGENT_HTTP_ENABLED", ""))
                .toLowerCase(Locale.ROOT);
        if (FALSE_WORDS.contains(httpEnabled)) {
            LOG.warn("template env disables AGENT_HTTP_ENABLED; gateway SSE direct "
                    + "connect will fail for pods of this template");
        }
        return new BuiltEnv(env, ssePort);
    }

    private List<String> buildCommand(Map<String, String> env) {
        String python = environment.getProperty("AGENT_RUNTIME_SUBPROCESS_PYTHON");
        python = (isNullOrEmpty(python) ? defaultPythonExecutable() : python).trim();
        String launcherScript = environment.getProperty("AGENT_RUNTIME_SUBPROCESS_LAUNCHER_SCRIPT");
        launcherScript = launcherScript == null ? "" : launcherScript.trim();
        String port = env.getOrDefault("AGENT_SERVER_PORT", "0");
        if (!launcherScript.isEmpty()) {
            return List.of(python, launcherScript, "--port", port);
        }
        String module = environment.getProperty("AGENT_RUNTIME_SUBPROCESS_MODULE");
        module = (isNullOrEmpty(module) ? DEFAULT_MODULE : module).trim();
        return List.of(python, "-m", module, "--port", port);
    }

    /**
     * TCP liveness (aligned with ProcessServiceHandler): connectable port means ready, no WS handshake (under
     * enforced auth a handshake without a token is rejected; TCP has the same semantics as a K8s readiness probe).
     */
    private void waitUntilReady(Proc book) throws TimeoutException, InterruptedException {
        long deadline = System.nanoTime() + (long) (readyTimeout * 1_000_000_000L);
        Exception lastError = null;
        while (System.nanoTime() - deadline < 0) {
            if (!book.alive()) {
                throw new IllegalStateException("agentserver process exited early with code "
                        + book.exitCodeText() + " (log: " + book.logFile() + ")");
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, book.ssePort()), READY_CONNECT_TIMEOUT_MILLIS);
                return;
            } catch (IOException exc) {
                lastError = exc;
                Thread.sleep((long) (readyPollInterval * 1000));
            }
        }
        throw new TimeoutException("agentserver not ready within " + readyTimeout + "s host=" + host + " port="
                + book.ssePort() + " last_error=" + (lastError == null ? "None" : lastError.getMessage()));
    }

    // -------------------------------------------------------------- Module-level helpers

    /**
     * Bootstrap env of the child: allow-listed system variables with a non-empty value.
     *
     * @param lookup environment lookup (Python {@code os.environ})
     * @return mutable env map
     */
    public static Map<String, String> subprocessBootstrapEnv(UnaryOperator<String> lookup) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String key : SUBPROCESS_BOOTSTRAP_KEYS) {
            String value = lookup.apply(key);
            if (!isNullOrEmpty(value)) {
                env.put(key, value);
            }
        }
        return env;
    }

    /**
     * Random lower-case alphanumeric suffix.
     *
     * @param length suffix length
     * @return suffix
     */
    public static String randomSuffix(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(SUFFIX_ALPHABET.charAt(RANDOM.nextInt(SUFFIX_ALPHABET.length())));
        }
        return sb.toString();
    }

    /**
     * Asks the kernel for a free TCP port (bind then release immediately; standard practice, the race window is
     * acceptable).
     *
     * @return free port
     */
    public static int pickFreePort() {
        try (ServerSocket sock = new ServerSocket()) {
            sock.bind(new InetSocketAddress("127.0.0.1", 0));
            return sock.getLocalPort();
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot allocate a free local port", exc);
        }
    }

    /**
     * Parses {@code AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP}.
     *
     * @param rawValue raw env value, may be {@code null}
     * @return port-name to env-var mapping (insertion ordered)
     * @throws IllegalArgumentException when the value is not a JSON object of non-empty strings
     */
    public static Map<String, String> readPortEnvMap(String rawValue) {
        String raw = rawValue == null ? "" : rawValue.strip();
        if (raw.isEmpty()) {
            return new LinkedHashMap<>(DEFAULT_PORT_ENV_MAP);
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(raw);
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("invalid JSON in AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP: "
                    + exc.getOriginalMessage(), exc);
        }
        boolean valid = parsed != null && parsed.isObject();
        if (valid) {
            Iterator<Map.Entry<String, JsonNode>> it = parsed.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> field = it.next();
                if (field.getKey().isEmpty() || !field.getValue().isTextual() || field.getValue().asText().isEmpty()) {
                    valid = false;
                    break;
                }
            }
        }
        if (!valid) {
            throw new IllegalArgumentException("AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP must be a JSON object "
                    + "of port-name -> env-var strings, got " + pyRepr(raw));
        }
        Map<String, String> result = new LinkedHashMap<>();
        parsed.fields().forEachRemaining(field -> result.put(field.getKey(), field.getValue().asText()));
        return result;
    }

    /**
     * Expands {@code ${VAR}} references of a template env value from the runtime process env; unresolvable
     * references are kept literally with a WARNING. {@code $VAR} (shell form) is left untouched.
     *
     * @param value template env value
     * @param lookup environment lookup (Python {@code os.environ.get})
     * @return expanded value
     */
    public static String expandEnvRefs(String value, UnaryOperator<String> lookup) {
        Matcher matcher = ENV_REF_PATTERN.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String resolved = lookup.apply(name);
            String replacement;
            if (resolved == null) {
                LOG.warn("pod template env ${{}} not resolvable in runtime process env; kept literal", name);
                replacement = matcher.group(0);
            } else {
                replacement = resolved;
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * This client only creates Pods with its own label; a selector of another component (such as a sidecar
     * cleanup target) always yields the empty set, the same as K8s label filtering.
     *
     * @param selector label selector
     * @return whether the selector matches this client's Pods
     */
    public static boolean matchesSelector(String selector) {
        return "".equals(selector) || (Models.POD_LABEL_KEY + "=" + Models.POD_LABEL_VALUE).equals(selector);
    }

    private static Map<String, String> defaultPortEnvMap() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("sse", "AGENT_HTTP_PORT");
        map.put("ws", "AGENT_SERVER_PORT");
        return Collections.unmodifiableMap(map);
    }

    private static Set<String> declaredPortNames(Object ports) {
        Set<String> declared = new HashSet<>();
        if (!(ports instanceof List<?> list)) {
            return declared;
        }
        for (Object item : list) {
            Optional<Map<String, Object>> maybePort = asStringMap(item);
            if (maybePort.isEmpty() || !isTruthy(maybePort.get().get("name"))) {
                continue;
            }
            Map<String, Object> port = maybePort.get();
            // Python int(p.get("container_port")) raises on a missing/invalid port; keep that strictness.
            toInt(port.get("container_port"));
            declared.add(String.valueOf(port.get("name")));
        }
        return declared;
    }

    private static int toInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            return Integer.parseInt(text.trim());
        }
        throw new IllegalArgumentException("container_port must be an int, got " + value);
    }

    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> asStringMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return Optional.of((Map<String, Object>) map);
        }
        return Optional.empty();
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0;
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code Path.resolve()} (non-strict): absolute, symlinks of the existing prefix resolved, the missing
     * tail appended as is.
     */
    static Path resolvePath(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
        } catch (IOException exc) {
            // unreadable prefix: keep the lexical absolute path (Python resolve(strict=False) does not raise)
            LOG.debug("cannot resolve real path of {}: {}", existing, exc.getMessage());
            return absolute;
        }
    }

    private static boolean isNullOrEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static String defaultPythonExecutable() {
        return Proc.isWindows() ? "python" : "python3";
    }

    private static String pyRepr(String raw) {
        return "'" + raw.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
