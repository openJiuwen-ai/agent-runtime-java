/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.instance.InstanceService;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.manager.server.schemas.CreateInstanceBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.MySQLHandler;
import com.openjiuwen.runtime.foundation.db.PostgreSQLHandler;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Port of manager_server/core/deployment/service.py (module-level functions).
 *
 * <p>Startup sync of the injected {@code .env.custom} snapshot, the pre-step that creates the product databases,
 * the post-step that auto-registers the instance, orphan reconciliation and the background executor loop. The
 * Python app lifespan calls {@code sync_defaults_from_snapshot} and starts {@code run_deployment_executor_loop};
 * here both run on {@link ApplicationReadyEvent} (after table initialisation) and the loop stops on shutdown.
 *
 * <p>The bean is named {@code deploymentServiceModule}: several packages port a {@code service.py} into a class
 * named {@code Service}, and the default bean name {@code service} would clash.
 *
 * @since 2026-12-18
 */
@Component("deploymentServiceModule")
public class Service {
    /** Statuses of an active (not yet terminal) task. */
    public static final List<String> ACTIVE_STATUSES = List.of("pending", "running");

    /** Terminal statuses (parity with {@code _TERMINAL_STATUSES}). */
    static final List<String> TERMINAL_STATUSES = List.of("success", "failed", "cancelled", "interrupted");

    private static final Logger LOG = LoggerFactory.getLogger(Service.class);

    private static final String TASK_TABLE = DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF.tableName();
    private static final String DEFAULTS_TABLE = DeploymentModels.DEPLOYMENT_DEFAULT_ENV_TABLE_DEF.tableName();
    private static final String DEFAULTS_ROW_ID = "default";

    /** Claim polling interval. */
    private static final Duration CLAIM_INTERVAL = Duration.ofMillis(2000);

    /** Orphan reconciliation interval. */
    private static final Duration RECONCILE_INTERVAL = Duration.ofSeconds(60);

    private static final int MIN_STALE_SECONDS = 60;
    private static final int SCAN_LIMIT = 10_000;
    private static final int PENDING_BATCH = 50;
    private static final long SHUTDOWN_WAIT_SECONDS = 10L;
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss",
            Locale.ROOT);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DbHandler handler;
    private final Settings settings;
    private final EnvBuilder envBuilder;
    private final Toolkit toolkit;
    private final DeploymentService deploymentService;
    private final InstanceService instanceService;
    private final Clock clock;

    private final CountDownLatch stopLatch = new CountDownLatch(1);
    private ThreadPoolExecutor loopExecutor;
    private ThreadPoolExecutor workerExecutor;

    /**
     * Creates the module bean.
     *
     * @param handler manager database handler
     * @param settings manager settings
     * @param envBuilder env builder
     * @param toolkit tool tree helper
     * @param deploymentService deployment task service
     * @param instanceService instance service (auto-registration)
     * @param clockProvider optional clock bean, UTC system clock when absent
     */
    public Service(DbHandler handler, Settings settings, EnvBuilder envBuilder, Toolkit toolkit,
            DeploymentService deploymentService, InstanceService instanceService,
            ObjectProvider<Clock> clockProvider) {
        this.handler = handler;
        this.settings = settings;
        this.envBuilder = envBuilder;
        this.toolkit = toolkit;
        this.deploymentService = deploymentService;
        this.instanceService = instanceService;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
    }

    // ---------- Startup sync: the .env.custom snapshot injected by `manager up` ----------

    /**
     * Refreshes the default deployment parameters from {@code MANAGER_DEPLOY_ENV_JSON} at startup (the
     * {@code .env.custom} snapshot rendered and injected by {@code manager up}, non-sensitive keys only).
     *
     * <p>Injected keys override stored values: .env.custom is the authority for them, so after a version upgrade
     * re-running {@code manager up} and restarting picks up the new image tags automatically; other keys the
     * operator configured through the defaults API are kept. Does nothing when no snapshot is injected (e.g. a
     * local source run).
     *
     * @return number of keys applied
     */
    public int syncDefaultsFromSnapshot() {
        String raw = strip(settings.deployEnvSnapshot());
        if (raw.isEmpty()) {
            return 0;
        }
        JsonNode snapshot;
        try {
            snapshot = JSON.readTree(raw);
        } catch (JsonProcessingException exc) {
            LOG.warn("deployment_snapshot_invalid_json error={}", exc.getOriginalMessage());
            return 0;
        }
        Map<String, String> updates = new LinkedHashMap<>();
        if (snapshot != null && snapshot.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = snapshot.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey().strip().toUpperCase(Locale.ROOT);
                JsonNode rawValue = field.getValue();
                // Same policy as the injecting side: sensitive keys never enter the defaults (Deployment env is
                // plaintext)
                if (!EnvBuilder.ALLOWED_ENV_KEYS.contains(key) || EnvBuilder.isSensitiveKey(key)
                        || rawValue == null || rawValue.isNull()) {
                    continue;
                }
                String value = jsonScalarText(rawValue);
                if (value.strip().isEmpty()) {
                    continue;
                }
                try {
                    updates.put(key, EnvBuilder.validateEnvValue(key, value));
                } catch (IllegalArgumentException exc) {
                    LOG.debug("deployment_snapshot_skip_invalid key={}", key);
                }
            }
        }
        if (updates.isEmpty()) {
            return 0;
        }
        Map<String, String> merged = new LinkedHashMap<>(deploymentService.getDefaults());
        merged.putAll(updates);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("env_json", merged);
        data.put("updated_at", OffsetDateTime.now(clock));
        data.put("updated_by", "env-snapshot");
        handler.update(DEFAULTS_TABLE, Map.of("id", DEFAULTS_ROW_ID), data);
        LOG.info("deployment_defaults_synced keys={}", updates.size());
        return updates.size();
    }

    // ---------- Pre-step: pre-create the product databases ----------

    /**
     * Pre-creates the gateway/web databases before deploying (deploy.sh does not create databases; the runtime
     * database is created by the framework itself).
     *
     * <p>Reuses the foundation {@code init_database} (idempotent; PostgreSQL uses AUTOCOMMIT and handles 23505):
     * mysql/mariadb isolate per database {@code <module>_<ns>}; postgresql shares the database and isolates per
     * schema.
     *
     * @param env merged env
     * @param namespace target namespace
     */
    public void ensureProductDatabases(Map<String, String> env, String namespace) {
        Map<String, ?> conn = EnvBuilder.deriveDbConnection(env, toolkit.parseToolDefaults(), namespace);
        String host = pyStr(conn.get("host"));
        int port = (int) toLong(conn.get("port"));
        String user = pyStr(conn.get("user"));
        String password = pyStr(conn.get("password"));
        boolean postgres = "postgresql".equals(pyStr(conn.get("db_type")));
        for (Map<String, ?> item : EnvBuilder.deriveProductDatabases(env, namespace)) {
            String database = pyStr(item.get("database"));
            DbHandler target;
            if (postgres) {
                Object schema = item.get("schema");
                String schemaText = schema == null || pyStr(schema).isEmpty() ? "public" : pyStr(schema);
                target = new PostgreSQLHandler(
                        new PostgreSQLHandler.Params(host, port, database, schemaText, user, password));
            } else {
                target = new MySQLHandler(host, port, database, user, password);
            }
            try {
                target.initDatabase();
            } finally {
                target.disconnect();
            }
        }
    }

    // ---------- Post-step after success: auto-register the instance ----------

    /**
     * Result of {@link #registerInstanceForNamespace} (Python returns the tuple {@code (instance_jid, note)}).
     *
     * @param instanceJid registered or reused cluster id, empty when registration failed
     * @param note note for {@code progress.auto_register}, empty when none
     */
    public record RegistrationResult(Optional<String> instanceJid, Optional<String> note) {
    }

    /**
     * Registers the instance derived from the namespace after a successful deployment.
     *
     * <p>Reuses {@code InstanceService.create} (including the liveness probe on creation; a probe/registration
     * failure does not change the task's terminal state, a note asks for manual registration). An existing
     * instance with the same gateway host is reused (idempotent re-run).
     *
     * @param task task fields (see {@link #taskFields})
     * @return instance id and note
     */
    public RegistrationResult registerInstanceForNamespace(Map<String, Object> task) {
        String namespace = pyStr(task.get("namespace"));
        Map<String, ?> hosts = EnvBuilder.deriveInstanceHosts(namespace);
        Map<String, Object> params = asMap(task.get("params"));
        String requestedId = strip(orEmpty(params.get("cluster_id")));
        String gatewayHost = pyStr(hosts.get("gateway_host"));
        List<Map<String, Object>> existing = handler.listRecords("instance_info",
                Map.of("gateway_host", gatewayHost), 1, 0);
        if (!existing.isEmpty()) {
            String existingId = orEmpty(existing.get(0).get("cluster_id"));
            if (!requestedId.isEmpty() && !requestedId.equals(existingId)) {
                return new RegistrationResult(Optional.empty(), Optional.of("部署成功但实例自动注册失败: "
                        + "Gateway 地址已绑定集群 " + existingId + "，"
                        + "与指定的集群 ID " + requestedId + " 不一致（可手工登记）"));
            }
            return new RegistrationResult(Optional.of(existingId), Optional.of("命中已有实例（同 Gateway host），跳过重复注册"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deploy_source", "manager-deploy");
        data.put("deployment_id", task.get("deployment_id"));
        String clusterName = orEmpty(task.get("cluster_name"));
        String createdBy = orEmpty(task.get("created_by"));
        CreateInstanceBody body = new CreateInstanceBody(
                requestedId.isEmpty() ? null : requestedId,
                clusterName.isEmpty() ? namespace : clusterName,
                null,
                namespace,
                "default",
                createdBy.isEmpty() ? "manager-deploy" : createdBy,
                gatewayHost,
                pyStr(hosts.get("runtime_host")),
                data);
        Object row;
        try {
            row = instanceService.create(body);
        } catch (IllegalArgumentException exc) {
            return new RegistrationResult(Optional.empty(),
                    Optional.of("部署成功但实例自动注册失败: " + exc.getMessage() + "（可手工登记）"));
        }
        // InstanceService.create returns a dict (or a row object); take cluster_id
        String jid = row instanceof Map ? orEmpty(((Map<?, ?>) row).get("cluster_id")) : "";
        return new RegistrationResult(Optional.of(jid), Optional.empty());
    }

    // ---------- Executor loop ----------

    /**
     * Raw field view used inside the executor (datetimes keep their native type).
     *
     * @param row task row
     * @return task fields
     */
    static Map<String, Object> taskFields(Map<String, Object> row) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("deployment_id", row.getOrDefault("deployment_id", ""));
        fields.put("namespace", row.getOrDefault("namespace", ""));
        fields.put("cluster_name", row.getOrDefault("cluster_name", ""));
        fields.put("deploy_mode", row.getOrDefault("deploy_mode", "full"));
        fields.put("params", asMap(row.get("params")));
        fields.put("defaults_snapshot", asMap(row.get("defaults_snapshot")));
        fields.put("created_by", row.getOrDefault("created_by", "system"));
        return fields;
    }

    /**
     * Runs one task: pre-create databases (up only) -> deploy/undeploy subprocess -> auto-register after success
     * (up only).
     *
     * @param task task fields
     */
    void executeTask(Map<String, Object> task) {
        String deploymentId = pyStr(task.get("deployment_id"));
        String namespace = pyStr(task.get("namespace"));
        Map<String, Object> params = asMap(task.get("params"));
        String action = orDefault(params.get("action"), "up");
        Map<String, String> merged;
        try {
            merged = envBuilder.mergeEnv(toStringMap(asMap(task.get("defaults_snapshot"))),
                    toStringMap(asMap(params.get("env"))));
            if (!"down".equals(action)) {
                ensureProductDatabases(merged, namespace);
            }
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: any pre-step failure fails the task instead of killing the worker
            LOG.warn("deployment_precheck_failed deployment_id={} error={}", deploymentId, exc.toString());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "failed");
            data.put("phase", "preflight");
            data.put("error_summary", "部署前置失败: " + exceptionText(exc));
            data.put("finished_at", OffsetDateTime.now(clock));
            data.put("updated_at", OffsetDateTime.now(clock));
            handler.update(TASK_TABLE, Map.of("deployment_id", deploymentId), data);
            return;
        }

        String envContent = EnvBuilder.buildEnvCustom(merged, namespace);
        Object waitTimeout = params.get("wait_timeout_secs");
        Integer waitTimeoutSecs = waitTimeout == null ? null : (int) toLong(waitTimeout);
        Map<String, Object> result = newRunner(task, envContent, waitTimeoutSecs, action).run();

        if (!"success".equals(result.get("status"))) {
            return;
        }
        if ("down".equals(action)) {
            // Undeploy succeeded: instance records and databases are left untouched (data kept); hint at manual
            // cleanup
            Map<String, Object> progress = readProgress(deploymentId);
            progress.put("undeploy", "卸载完成；实例记录与业务数据库未自动清理，可在集群管理删除实例");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("progress", progress);
            data.put("updated_at", OffsetDateTime.now(clock));
            handler.update(TASK_TABLE, Map.of("deployment_id", deploymentId), data);
            return;
        }
        RegistrationResult registration;
        try {
            registration = registerInstanceForNamespace(task);
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: a registration crash only becomes a note on the task
            registration = new RegistrationResult(Optional.empty(),
                    Optional.of("实例自动注册异常: " + exceptionText(exc)));
        }
        // Progress must not be rebuilt from `result`: runner.run() only returns the status triple and the runner
        // already persisted the terminal progress. Read the existing progress back and only add the auto_register
        // note, otherwise the component timeline / log truncation marker would be wiped (regression found in E2E).
        Map<String, Object> progress = readProgress(deploymentId);
        registration.note().filter(note -> !note.isEmpty()).ifPresent(note -> progress.put("auto_register", note));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("instance_jid", registration.instanceJid().filter(jid -> !jid.isEmpty()).orElse(null));
        data.put("progress", progress);
        data.put("updated_at", OffsetDateTime.now(clock));
        handler.update(TASK_TABLE, Map.of("deployment_id", deploymentId), data);
    }

    /**
     * Creates the subprocess runner of one task (a seam so tests can replace the runner, as the Python tests
     * monkeypatch {@code service.DeployRunner}).
     *
     * @param task task fields
     * @param envContent rendered {@code .env.custom}
     * @param waitTimeoutSecs optional pod readiness budget
     * @param action {@code up} or {@code down}
     * @return runner
     */
    DeployRunner newRunner(Map<String, Object> task, String envContent, Integer waitTimeoutSecs, String action) {
        return new DeployRunner(handler, task, envContent, waitTimeoutSecs, action,
                new DeployRunner.Deps(settings, toolkit, clock));
    }

    /**
     * Running tasks whose heartbeat timed out become {@code interrupted} (fallback for a dead/restarted owner
     * replica; idempotent, safe to repeat).
     *
     * @return number of interrupted tasks
     */
    public int reconcileStale() {
        long threshold = Math.max(MIN_STALE_SECONDS, settings.deployHeartbeatStaleSeconds());
        OffsetDateTime now = OffsetDateTime.now(clock);
        int interrupted = 0;
        List<Map<String, Object>> rows = handler.listRecords(TASK_TABLE, Map.of("status", "running"), SCAN_LIMIT, 0);
        for (Map<String, Object> row : rows) {
            Object rawStamp = row.get("heartbeat_at") != null ? row.get("heartbeat_at") : row.get("started_at");
            Optional<Instant> stamp = toInstant(rawStamp);
            if (stamp.isEmpty()) {
                continue;
            }
            double elapsed = Duration.between(stamp.get(), now.toInstant()).toNanos() / 1e9;
            if (elapsed <= threshold) {
                continue;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "interrupted");
            data.put("error_summary", "执行方心跳超时（manager-server 重启或副本死亡），任务中断；"
                    + "deploy.sh 幂等，重新发起部署即可恢复");
            data.put("finished_at", now);
            data.put("updated_at", now);
            handler.update(TASK_TABLE, Map.of("deployment_id", row.getOrDefault("deployment_id", "")), data);
            interrupted++;
        }
        if (interrupted > 0) {
            LOG.warn("deployment_reconcile_interrupted count={}", interrupted);
        }
        return interrupted;
    }

    /**
     * Application start hook (Python app lifespan): sync the injected defaults snapshot, then start the executor
     * loop.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        try {
            syncDefaultsFromSnapshot();
        } catch (RuntimeException exc) {
            // Top-level startup boundary: a failed snapshot sync must not prevent the executor from starting
            LOG.warn("deployment_snapshot_sync_failed error={}", exc.toString());
        }
        startExecutorLoop();
    }

    /**
     * Starts the background executor loop ({@code run_deployment_executor_loop}); idempotent.
     */
    public synchronized void startExecutorLoop() {
        if (loopExecutor != null) {
            return;
        }
        int maxConcurrent = Math.max(1, settings.deployMaxConcurrent());
        workerExecutor = new ThreadPoolExecutor(maxConcurrent, maxConcurrent, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(maxConcurrent), namedFactory("deployment-worker-"));
        loopExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), namedFactory("deployment-executor-"));
        loopExecutor.execute(this::runDeploymentExecutorLoop);
    }

    /**
     * Stops the executor loop (Python: {@code stop.set()} then cancel); in-flight tasks are interrupted.
     */
    @PreDestroy
    public synchronized void stopExecutorLoop() {
        stopLatch.countDown();
        if (loopExecutor == null) {
            return;
        }
        loopExecutor.shutdown();
        try {
            if (!loopExecutor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                loopExecutor.shutdownNow();
            }
            workerExecutor.shutdownNow();
            if (!workerExecutor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warn("deployment_workers_not_terminated");
            }
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            loopExecutor.shutdownNow();
            workerExecutor.shutdownNow();
        }
    }

    /**
     * Background loop: claims pending tasks (atomic conditional update) with bounded concurrency.
     *
     * <p>Only one task per namespace runs at a time (DB re-check before the claim plus this replica's in-flight
     * map). Python passes a redis argument only to align with the other background loops; claiming does not use
     * redis.
     */
    void runDeploymentExecutorLoop() {
        int maxConcurrent = Math.max(1, settings.deployMaxConcurrent());
        Map<String, Future<?>> inflight = new LinkedHashMap<>();
        Long lastReconcile = null;
        LOG.info("deployment_executor_started");
        while (stopLatch.getCount() > 0) {
            try {
                inflight.values().removeIf(Future::isDone);
                long now = System.nanoTime();
                if (lastReconcile == null || now - lastReconcile >= RECONCILE_INTERVAL.toNanos()) {
                    lastReconcile = now;
                    reconcileStale();
                }
                if (inflight.size() < maxConcurrent) {
                    claimPending(inflight, maxConcurrent);
                }
            } catch (RuntimeException exc) {
                // Mirrors Python `except Exception`: one failed iteration must not stop the resident loop
                LOG.warn("deployment_executor_error error={}", exc.toString());
            }
            try {
                if (stopLatch.await(CLAIM_INTERVAL.toMillis(), TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        LOG.info("deployment_executor_stopped");
    }

    private void claimPending(Map<String, Future<?>> inflight, int maxConcurrent) {
        List<Map<String, Object>> pending = handler.listRecords(TASK_TABLE, Map.of("status", "pending"),
                PENDING_BATCH, 0, List.of(Map.entry("created_at", false)));
        for (Map<String, Object> row : pending) {
            if (inflight.size() >= maxConcurrent) {
                break;
            }
            Map<String, Object> fields = taskFields(row);
            String namespace = pyStr(fields.get("namespace"));
            if (inflight.containsKey(namespace)) {
                continue;
            }
            Map<String, Object> runningFilter = new LinkedHashMap<>();
            runningFilter.put("namespace", namespace);
            runningFilter.put("status", "running");
            if (!handler.listRecords(TASK_TABLE, runningFilter, 1, 0).isEmpty()) {
                // Another replica is running this namespace
                continue;
            }
            Map<String, Object> claimFilter = new LinkedHashMap<>();
            claimFilter.put("deployment_id", fields.get("deployment_id"));
            claimFilter.put("status", "pending");
            Map<String, Object> claimData = new LinkedHashMap<>();
            claimData.put("status", "running");
            claimData.put("started_at", OffsetDateTime.now(clock));
            claimData.put("heartbeat_at", OffsetDateTime.now(clock));
            claimData.put("updated_at", OffsetDateTime.now(clock));
            if (handler.update(TASK_TABLE, claimFilter, claimData).isEmpty()) {
                // Claimed first by another replica, or cancelled
                continue;
            }
            inflight.put(namespace, workerExecutor.submit(() -> runClaimed(fields)));
        }
    }

    private void runClaimed(Map<String, Object> fields) {
        try {
            executeTask(fields);
        } catch (RuntimeException exc) {
            // Python gathers task results with return_exceptions=True: a crashed task is only logged
            LOG.warn("deployment_task_crashed deployment_id={} error={}", fields.get("deployment_id"),
                    exc.toString());
        }
    }

    private Map<String, Object> readProgress(String deploymentId) {
        Optional<Map<String, Object>> row = handler.get(TASK_TABLE, Map.of("deployment_id", deploymentId));
        return row.map(r -> asMap(r.get("progress"))).orElseGet(LinkedHashMap::new);
    }

    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, exc) -> LOG.error("uncaught error in {}", t.getName(), exc));
            return thread;
        };
    }

    // ---------- Row views (module-level helpers shared with DeploymentService) ----------

    /**
     * API view of a task row ({@code _row_to_dict}).
     *
     * <p>Note: defaults_snapshot holds plaintext passwords and is only consumed inside the executor
     * ({@link #taskFields}); it never enters the API view. params.env holds the user's request overrides, which
     * may carry passwords as well, so it is masked before output.
     *
     * @param row task row
     * @return API view
     */
    static Map<String, Object> rowToDict(Map<String, Object> row) {
        Map<String, Object> params = asMap(row.get("params"));
        Object env = params.get("env");
        if (env instanceof Map) {
            params.put("env", new LinkedHashMap<>(EnvBuilder.maskSensitiveEnv(toStringMap((Map<?, ?>) env))));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("deployment_id", row.getOrDefault("deployment_id", ""));
        view.put("action", orDefault(params.get("action"), "up"));
        view.put("namespace", row.getOrDefault("namespace", ""));
        view.put("cluster_name", row.getOrDefault("cluster_name", ""));
        view.put("deploy_mode", row.getOrDefault("deploy_mode", ""));
        view.put("status", row.getOrDefault("status", ""));
        view.put("phase", row.getOrDefault("phase", ""));
        view.put("progress", asMap(row.get("progress")));
        view.put("params", params);
        view.put("tool_version", row.getOrDefault("tool_version", ""));
        view.put("instance_jid", row.get("instance_jid"));
        view.put("exit_code", row.get("exit_code"));
        view.put("error_summary", row.get("error_summary"));
        view.put("cancel_requested", truthy(row.getOrDefault("cancel_requested", false)));
        view.put("created_by", row.getOrDefault("created_by", ""));
        view.put("created_at", isoDatetime(row.get("created_at")));
        view.put("updated_at", isoDatetime(row.get("updated_at")));
        view.put("started_at", isoDatetime(row.get("started_at")));
        view.put("finished_at", isoDatetime(row.get("finished_at")));
        return view;
    }

    /**
     * List summary of an API view ({@code _summary_of}).
     *
     * @param rowDict API view from {@link #rowToDict}
     * @return summary
     */
    static Map<String, Object> summaryOf(Map<String, Object> rowDict) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String key : List.of("deployment_id", "action", "namespace", "cluster_name", "deploy_mode", "status",
                "phase", "instance_jid", "error_summary", "created_by", "created_at", "started_at", "finished_at")) {
            summary.put(key, rowDict.get(key));
        }
        return summary;
    }

    // ---------- Small Python-semantics helpers ----------

    /**
     * {@code infrastructure.utils.iso_datetime}: ISO-8601 UTC with a trailing {@code Z}; DB values are UTC
     * wall-clock {@link LocalDateTime}s.
     *
     * @param value datetime value or null
     * @return ISO text or null
     */
    static String isoDatetime(Object value) {
        Optional<Instant> instant = toInstant(value);
        if (instant.isEmpty()) {
            return value == null ? null : value.toString();
        }
        LocalDateTime utc = LocalDateTime.ofInstant(instant.get(), ZoneOffset.UTC);
        StringBuilder text = new StringBuilder(ISO_SECONDS.format(utc));
        int micros = utc.getNano() / 1000;
        if (micros != 0) {
            text.append('.').append(String.format(Locale.ROOT, "%06d", micros));
        }
        return text.append('Z').toString();
    }

    static Optional<Instant> toInstant(Object value) {
        if (value instanceof LocalDateTime) {
            return Optional.of(((LocalDateTime) value).toInstant(ZoneOffset.UTC));
        }
        if (value instanceof OffsetDateTime) {
            return Optional.of(((OffsetDateTime) value).toInstant());
        }
        if (value instanceof ZonedDateTime) {
            return Optional.of(((ZonedDateTime) value).toInstant());
        }
        if (value instanceof Instant) {
            return Optional.of((Instant) value);
        }
        if (value instanceof java.util.Date) {
            return Optional.of(((java.util.Date) value).toInstant());
        }
        return Optional.empty();
    }

    /**
     * {@code dict(x or {})} for a JSON column value.
     *
     * @param value value
     * @return mutable copy, empty when not a map
     */
    static Map<String, Object> asMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    /**
     * Converts an env-like map to string values (nulls are kept as null).
     *
     * @param value source map
     * @return string map
     */
    static Map<String, String> toStringMap(Map<?, ?> value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value == null) {
            return result;
        }
        for (Map.Entry<?, ?> entry : value.entrySet()) {
            Object v = entry.getValue();
            result.put(String.valueOf(entry.getKey()), v == null ? null : pyStr(v));
        }
        return result;
    }

    /**
     * Python {@code str(x)} for scalars ({@code None} -&gt; {@code "None"}, booleans capitalised).
     *
     * @param value value
     * @return text
     */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return value.toString();
    }

    /**
     * Python {@code str(x or "")}.
     *
     * @param value value
     * @return text, empty for falsy values
     */
    static String orEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code str(x or default)}.
     *
     * @param value value
     * @param fallback default
     * @return text
     */
    static String orDefault(Object value, String fallback) {
        return truthy(value) ? pyStr(value) : fallback;
    }

    /**
     * Python {@code str(x or "").strip()} for strings.
     *
     * @param value value
     * @return stripped text
     */
    static String strip(String value) {
        return value == null ? "" : value.strip();
    }

    /**
     * Python truthiness.
     *
     * @param value value
     * @return truthiness
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code int(x or 0)}.
     *
     * @param value number or numeric text
     * @return long value
     */
    static long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null) {
            return 0L;
        }
        String text = value.toString().strip();
        return text.isEmpty() ? 0L : Long.parseLong(text);
    }

    private static String exceptionText(Throwable exc) {
        return exc.getMessage() == null ? "" : exc.getMessage();
    }

    private static String jsonScalarText(JsonNode node) {
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? "True" : "False";
        }
        if (node.isValueNode()) {
            return node.asText();
        }
        return node.toString();
    }
}
