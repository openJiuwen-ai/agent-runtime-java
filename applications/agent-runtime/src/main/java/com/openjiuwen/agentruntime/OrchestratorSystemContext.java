/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.evaluation.Collector;
import com.openjiuwen.agentruntime.evaluation.EvaluationCollector;
import com.openjiuwen.agentruntime.evaluation.EvaluationState;
import com.openjiuwen.agentruntime.evaluation.Evaluator;
import com.openjiuwen.agentruntime.evaluation.ScopeTelemetryBuffer;
import com.openjiuwen.agentruntime.resourcemanager.K8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.agentruntime.resourcemanager.ResourceSweeper;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStore;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule;
import com.openjiuwen.agentruntime.sessionmanager.ContainerSpec;
import com.openjiuwen.agentruntime.sessionmanager.PeriodicRefresher;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;
import com.openjiuwen.agentruntime.sessionmanager.SessionSweeper;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;
import com.openjiuwen.runtime.foundation.security.MTLSDeploymentIdentity;
import com.openjiuwen.runtime.service.DatabaseUnavailable;
import com.openjiuwen.runtime.service.LockBackendUnavailable;
import com.openjiuwen.runtime.service.RedisUnavailable;
import com.openjiuwen.runtime.service.ServiceConfig;
import com.openjiuwen.runtime.service.context.RedisCompat;

/**
 * Port of agent_runtime/main.py (class OrchestratorSystemContext).
 *
 * <p>Session-manager side system context: cascades the lifecycle of the resource-manager context, the two
 * facades and all background jobs. Python runs it from the App lifespan ({@code ctx_factory} returns this
 * context, {@code start()} / {@code stop()} cascade the rest); here it is a {@link SmartLifecycle} bean in a
 * phase that starts before the embedded web server and stops after it, so the process only serves once the
 * context is up (start-time fail-fast: Redis/DB unavailable means the process does not start).
 *
 * <p>The two Python {@code SystemContext}s point at the <b>same Redis and the same DB</b> and only differ in
 * their key prefix; the RM context neither owns the DB nor Redis. Its start is therefore only the readiness
 * checks, and its jobs use the same Redis and instance id, so both are folded into this class. The module
 * graph that Python builds in {@code _bind_modules} is the Spring bean graph of {@link Main}.
 *
 * <p>Fields mirror the Python attributes read by the diagnostics API ({@code sm_facade}, {@code rm_facade},
 * {@code sm_config_store}, {@code sm_sweeper}, {@code rm_sweeper}, {@code periodic_refresher},
 * {@code eval_state}, {@code eval_telemetry}, {@code eval_collector}, {@code evaluator}, {@code arc},
 * {@code settings}, {@code link_mtls}, {@code k8s}, {@code instance_id}).
 *
 * @since 2026-12-18
 */
public class OrchestratorSystemContext implements SmartLifecycle {
    /** Lifecycle phase: after ordinary beans, before the web server (Spring Boot starts it near MAX - 2048). */
    public static final int PHASE = Integer.MAX_VALUE - 4096;

    /** Upper bound of each start-time readiness probe (seconds). */
    public static final double STARTUP_CHECK_TIMEOUT_SEC = 10.0;

    /** Queue capacity of the single-thread helper workers (probes, telemetry flush). */
    private static final int WORKER_QUEUE_CAPACITY = 4;

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime");

    private final Resources resources;

    private final Modules modules;

    private final String instanceId;

    private final boolean ownsResources;

    private final Object lifecycleLock = new Object();

    private volatile boolean running;

    private List<JobRunner> jobs = new ArrayList<>();

    private ScheduledThreadPoolExecutor telemetryLoop;

    private ThreadPoolExecutor telemetryWorker;

    private ThreadPoolExecutor reindexExecutor;

    private Future<?> reindexTask;

    private final List<String> activeResources = new ArrayList<>();

    /**
     * Shared physical resources and configuration (Python constructor keyword arguments).
     *
     * @param redis coordination Redis (shared by the SM and RM contexts)
     * @param db shared DB handler (unconnected until {@link #start()} when owned)
     * @param k8s pod client (K8s / fake / subprocess)
     * @param settings framework configuration ({@code ServiceConfig})
     * @param arc agent-runtime configuration
     * @param linkMtls link mTLS configuration
     * @param keyConfig key-prefix helpers ({@code job_lock_key})
     * @param linkBindingState local link binding state sync
     * @since 2026-12-18
     */
    public record Resources(
        StringRedisTemplate redis,
        DbHandler db,
        K8sPodClient k8s,
        ServiceConfig settings,
        AgentRuntimeConfig arc,
        LinkMTLSConfig linkMtls,
        Config keyConfig,
        LinkBindingState linkBindingState) {
    }

    /**
     * Module graph built by Python {@code _bind_modules}.
     *
     * @param smFacade session manager facade
     * @param rmFacade resource manager facade
     * @param smConfigStore routing configuration store
     * @param smSweeper session sweeper
     * @param periodicRefresher template-level periodic refresher
     * @param rmSweeper resource sweeper
     * @param evalState evaluation Redis facade
     * @param evalTelemetry per-replica counter buffer
     * @param evalCollector evaluation collector
     * @param evaluator system self-evaluator
     * @since 2026-12-18
     */
    public record Modules(
        SessionManagerFacade smFacade,
        ResourceManagerFacade rmFacade,
        ConfigStore smConfigStore,
        SessionSweeper smSweeper,
        PeriodicRefresher periodicRefresher,
        ResourceSweeper rmSweeper,
        EvaluationState evalState,
        ScopeTelemetryBuffer evalTelemetry,
        EvaluationCollector evalCollector,
        Evaluator evaluator) {
    }

    /**
     * Creates the context.
     *
     * @param resources shared resources
     * @param modules bound modules
     * @param instanceId process instance id ({@code hostname:uuid8})
     * @param ownsResources whether this context initialises/connects and disconnects the DB (Python
     *     {@code owns_resources}, false only in multi-instance tests sharing one DB)
     */
    public OrchestratorSystemContext(Resources resources, Modules modules, String instanceId,
        boolean ownsResources) {
        this.resources = Objects.requireNonNull(resources, "resources");
        this.modules = Objects.requireNonNull(modules, "modules");
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
        this.ownsResources = ownsResources;
    }

    // -------------------------------------------------------------- accessors

    /**
     * Process instance id.
     *
     * @return the id
     */
    public String instanceId() {
        return instanceId;
    }

    /**
     * Agent-runtime configuration.
     *
     * @return the configuration
     */
    public AgentRuntimeConfig arc() {
        return resources.arc();
    }

    /**
     * Framework configuration.
     *
     * @return the configuration
     */
    public ServiceConfig settings() {
        return resources.settings();
    }

    /**
     * Link mTLS configuration.
     *
     * @return the configuration
     */
    public LinkMTLSConfig linkMtls() {
        return resources.linkMtls();
    }

    /**
     * Pod client.
     *
     * @return the client
     */
    public K8sPodClient k8s() {
        return resources.k8s();
    }

    /**
     * Shared Redis.
     *
     * @return the template
     */
    public StringRedisTemplate redis() {
        return resources.redis();
    }

    /**
     * Shared DB handler.
     *
     * @return the handler
     */
    public DbHandler db() {
        return resources.db();
    }

    /**
     * Bound modules ({@code sm_facade}, {@code rm_facade}, {@code sm_config_store}, ...).
     *
     * @return the modules
     */
    public Modules modules() {
        return modules;
    }

    /**
     * Session manager facade ({@code sm_facade}).
     *
     * @return the facade
     */
    public SessionManagerFacade smFacade() {
        return modules.smFacade();
    }

    /**
     * Resource manager facade ({@code rm_facade}).
     *
     * @return the facade
     */
    public ResourceManagerFacade rmFacade() {
        return modules.rmFacade();
    }

    /**
     * Routing configuration store ({@code sm_config_store}).
     *
     * @return the store
     */
    public ConfigStore smConfigStore() {
        return modules.smConfigStore();
    }

    /**
     * Session sweeper ({@code sm_sweeper}).
     *
     * @return the sweeper
     */
    public SessionSweeper smSweeper() {
        return modules.smSweeper();
    }

    /**
     * Template-level periodic refresher ({@code periodic_refresher}).
     *
     * @return the refresher
     */
    public PeriodicRefresher periodicRefresher() {
        return modules.periodicRefresher();
    }

    /**
     * Resource sweeper ({@code rm_sweeper}).
     *
     * @return the sweeper
     */
    public ResourceSweeper rmSweeper() {
        return modules.rmSweeper();
    }

    /**
     * Evaluation Redis facade ({@code eval_state}).
     *
     * @return the state
     */
    public EvaluationState evalState() {
        return modules.evalState();
    }

    /**
     * Per-replica counter buffer ({@code eval_telemetry}).
     *
     * @return the buffer
     */
    public ScopeTelemetryBuffer evalTelemetry() {
        return modules.evalTelemetry();
    }

    /**
     * Evaluation collector ({@code eval_collector}).
     *
     * @return the collector
     */
    public EvaluationCollector evalCollector() {
        return modules.evalCollector();
    }

    /**
     * System self-evaluator ({@code evaluator}).
     *
     * @return the evaluator
     */
    public Evaluator evaluator() {
        return modules.evaluator();
    }

    /**
     * Key prefix of the SM context ({@code sm_key_prefix()}).
     *
     * @return the prefix
     */
    public String keyPrefix() {
        return resources.keyConfig().smKeyPrefix();
    }

    /**
     * Key prefix of the RM context ({@code rm_key_prefix()}).
     *
     * @return the prefix
     */
    public String rmKeyPrefix() {
        return resources.keyConfig().rmKeyPrefix();
    }

    // -------------------------------------------------------------- jobs

    /**
     * Builds a single-leader periodic job with this process's Redis and instance id
     * ({@code SystemContext.create_single_leader_job}).
     *
     * @param name job name
     * @param onTick tick callback
     * @param intervalSec interval in seconds
     * @param lockKey execution lock key
     * @param tickTimeoutSec upper bound of one tick in seconds, {@code null} for none
     * @return the runner (not started)
     */
    public JobRunner createSingleLeaderJob(String name, Runnable onTick, int intervalSec, String lockKey,
        Integer tickTimeoutSec) {
        return JobRunner.builder(resources.redis(), instanceId, name, onTick)
            .intervalSec(intervalSec)
            .lockKey(lockKey)
            .tickTimeoutSec(tickTimeoutSec == null ? null : tickTimeoutSec.doubleValue())
            .build();
    }

    /** All background jobs (tick-level leader lock; across replicas one replica runs each write). */
    private List<JobRunner> buildJobs() {
        AgentRuntimeConfig arc = resources.arc();
        Config keys = resources.keyConfig();
        List<JobRunner> out = new ArrayList<>();
        out.add(createSingleLeaderJob("sm_sweep", modules.smSweeper()::sweepOnce, arc.sweepInterval(),
            keys.jobLockKey("sm_sweep"), Main.TICK_TIMEOUTS.get("sm_sweep")));
        // The rm_* jobs belong to the RM context in Python (same Redis and instance id)
        out.add(createSingleLeaderJob("rm_autoscale", modules.rmSweeper()::autoscaleOnce, arc.autoscaleInterval(),
            keys.jobLockKey("rm_autoscale"), Main.TICK_TIMEOUTS.get("rm_autoscale")));
        out.add(createSingleLeaderJob("rm_reclaim", modules.rmSweeper()::reclaimOnce, arc.reclaimInterval(),
            keys.jobLockKey("rm_reclaim"), Main.TICK_TIMEOUTS.get("rm_reclaim")));
        out.add(createSingleLeaderJob("rm_watch", modules.rmSweeper()::watchOnce, arc.watchInterval(),
            keys.jobLockKey("rm_watch"), Main.TICK_TIMEOUTS.get("rm_watch")));
        out.add(createSingleLeaderJob("rm_reconcile", modules.rmSweeper()::reconcileOnce, arc.reconcileInterval(),
            keys.jobLockKey("rm_reconcile"), Main.TICK_TIMEOUTS.get("rm_reconcile")));
        // System self-evaluation (sys_eval produces reports on one replica, any replica can read them)
        out.add(createSingleLeaderJob("sys_sample", modules.evalCollector()::sampleOnce,
            Math.max(arc.evalSampleInterval(), 5), keys.jobLockKey("sys_sample"),
            Main.TICK_TIMEOUTS.get("sys_sample")));
        out.add(createSingleLeaderJob("sys_eval", modules.evaluator()::evaluateOnce,
            Math.max(arc.evalInterval(), 30), keys.jobLockKey("sys_eval"), Main.TICK_TIMEOUTS.get("sys_eval")));
        // Template-level periodic rebuild: always registered, refresh_once idles without enabled templates
        out.add(createSingleLeaderJob("periodic_refresh", modules.periodicRefresher()::refreshOnce,
            PeriodicRefresher.PERIODIC_REFRESH_INTERVAL_SEC, keys.jobLockKey("periodic_refresh"),
            Main.TICK_TIMEOUTS.get("periodic_refresh")));
        return out;
    }

    /**
     * Diagnostics: job name to scheduling interval (arc).
     *
     * @return the intervals
     */
    public Map<String, Integer> jobIntervals() {
        AgentRuntimeConfig arc = resources.arc();
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("sm_sweep", arc.sweepInterval());
        out.put("rm_autoscale", arc.autoscaleInterval());
        out.put("rm_reclaim", arc.reclaimInterval());
        out.put("rm_watch", arc.watchInterval());
        out.put("rm_reconcile", arc.reconcileInterval());
        out.put("sys_sample", arc.evalSampleInterval());
        out.put("sys_eval", arc.evalInterval());
        out.put("periodic_refresh", PeriodicRefresher.PERIODIC_REFRESH_INTERVAL_SEC);
        return out;
    }

    /**
     * Diagnostics: interval / timeout / counters / current leader of the background jobs
     * ({@code /visualization/overview}).
     *
     * @return one entry per job
     */
    public List<Map<String, Object>> jobsSnapshot() {
        Map<String, Integer> intervals = jobIntervals();
        StringRedisTemplate redis = resources.redis();
        List<Map<String, Object>> out = new ArrayList<>();
        List<JobRunner> current;
        synchronized (lifecycleLock) {
            current = List.copyOf(jobs);
        }
        for (JobRunner job : current) {
            Map<String, Object> entry = new LinkedHashMap<>(job.snapshot());
            entry.put("interval_sec", intervals.get(job.name()));
            entry.put("tick_timeout_sec", Main.TICK_TIMEOUTS.get(job.name()));
            // Leader identity: lock value "{name}:{instance_id}:{uuid4}" (TTL = lease; a key may be briefly
            // missing between ticks, leader=None is normal then)
            String lockKey = resources.keyConfig().jobLockKey(job.name());
            String token = redis.opsForValue().get(lockKey);
            if (token != null && !token.isEmpty()) {
                String prefix = job.name() + ":";
                String rest = token.startsWith(prefix) ? token.substring(prefix.length()) : token;
                int cut = rest.lastIndexOf(':');
                String leader = cut >= 0 ? rest.substring(0, cut) : rest;
                Long ttl = redis.getExpire(lockKey);
                Map<String, Object> leaderInfo = new LinkedHashMap<>();
                leaderInfo.put("instance_id", leader);
                leaderInfo.put("is_local", leader.equals(instanceId));
                leaderInfo.put("ttl_sec", ttl == null ? 0L : ttl);
                entry.put("leader", leaderInfo);
            } else {
                entry.put("leader", null);
            }
            out.add(entry);
        }
        return out;
    }

    // -------------------------------------------------------------- lifecycle

    @Override
    public int getPhase() {
        return PHASE;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running) {
                return;
            }
            doStart();
            running = true;
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            try {
                doStop();
            } finally {
                running = false;
            }
        }
    }

    private void doStart() {
        AgentRuntimeConfig arc = resources.arc();
        LinkMTLSConfig linkMtls = resources.linkMtls();
        // Fail-fast check of the routing supply mode (2026-10): link mTLS enforce needs certificate material
        // injected into the Pod, which externally pre-built Pods cannot get; started silently, the combination
        // would surface as an obscure https/certificate error at the first probe/addressing.
        if ("routing".equals(arc.deployMode()) && linkMtls.enforced()) {
            throw new IllegalArgumentException(
                "AGENT_RUNTIME_DEPLOY_MODE=routing is incompatible with link mTLS enforce: "
                    + "externally pre-built Pods cannot receive mTLS material (customer-managed StatefulSet)");
        }
        // Same for subprocess supply (fail-fast): local processes have no K8s link material injection channel.
        if ("subprocess".equals(arc.deployMode()) && linkMtls.enforced()) {
            throw new IllegalArgumentException(
                "AGENT_RUNTIME_DEPLOY_MODE=subprocess is incompatible with link mTLS enforce: "
                    + "local processes cannot receive mTLS material");
        }
        // No-Lua mode is set first (off is an explicit declaration; environments that forbid EVAL get no probe):
        // - process default -> the State facades settle on it at their first eval;
        // - framework memo -> tick locks / leader election take the WATCH path directly, no first-tick failure.
        RedisLuaMode.setDefault(arc.redisLua());
        RedisCompat.markEvalDisabled(resources.redis(), !arc.redisLua());
        if (!arc.redisLua()) {
            LOG.info("redis no-lua mode enabled (AGENT_RUNTIME_REDIS_LUA=off): "
                + "SM/RM state + framework locks run on WATCH/MULTI/EXEC");
        }
        ThreadPoolExecutor checks = newSingleWorker("sysctx-startup-check");
        try {
            startSmContext(checks);
            resources.linkBindingState().syncLocalLinkBindingState(resources.db(), linkMtls);
            startRmContext(checks);
        } catch (RuntimeException exc) {
            // Python SystemContext.start: on any failure release what was acquired, then re-raise
            stopResources(true);
            throw exc;
        } finally {
            checks.shutdownNow();
        }
        // Rebuild the routing snapshot at startup (removes the cold-start window of the first route; on failure
        // the first route rebuilds it)
        try {
            modules.smConfigStore().ensureSnapshot();
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": a snapshot failure must not block startup
            LOG.error("routing snapshot rebuild failed at startup (defer to first route)", exc);
        }
        try {
            resources.k8s().start();
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": an unavailable K8s only degrades scaling, it does not block start
            LOG.error("kubernetes client start failed (scale in/out degraded)", exc);
        }
        List<JobRunner> built = buildJobs();
        jobs = built;
        Map<String, Integer> intervalByName = jobIntervals();
        for (JobRunner job : built) {
            job.start();
            Object interval = intervalByName.containsKey(job.name()) ? intervalByName.get(job.name()) : "?";
            LOG.info("background job registered: name={} interval_sec={} tick_timeout_sec={}",
                job.name(), interval, Main.TICK_TIMEOUTS.get(job.name()));
        }
        // RM scope index backfill (one-off migration of existing databases, 2026-11): steady-state enumeration
        // reads the index set; this task is the only source of scopes created before the index existed. It MUST
        // run in the background: one full SCAN of a large shared Redis can take minutes (390 s measured on 1.13M
        // keys) and blocking start would kill the readiness probe. Replicas are mutually excluded by a Redis
        // lease; the completion marker is permanent.
        reindexExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
            new NamedThreadFactory("rm-scope-reindex"));
        reindexTask = reindexExecutor.submit(this::reindexRmScopes);
        // Counter buffer flusher: one per replica (a leader job would miss the buffers of non-leader replicas);
        // drain -> same-slot HINCRBY batch aggregation; failures wait for the next round (counts are delayed,
        // never lost)
        telemetryWorker = newSingleWorker("eval-telemetry-flush-worker");
        telemetryLoop = new ScheduledThreadPoolExecutor(1, new NamedThreadFactory("eval-telemetry-flush"));
        long flushMillis = (long) (Collector.FLUSH_INTERVAL_SEC * 1000);
        telemetryLoop.scheduleWithFixedDelay(this::telemetryFlushRound, flushMillis, flushMillis,
            TimeUnit.MILLISECONDS);
        logStartSummary();
    }

    /** Python {@code super().start()}: DB init/connect/tables, readiness probes, lock capability check. */
    private void startSmContext(ThreadPoolExecutor checks) {
        DbHandler db = resources.db();
        activeResources.add("db");
        if (ownsResources) {
            db.initDatabase();
            db.connect();
        }
        for (TableDefinition table : tableDefinitions()) {
            db.initTable(table);
        }
        if (!startupCheck(checks, this::dbReady, "database")) {
            throw new DatabaseUnavailable("database readiness check failed");
        }
        activeResources.add("redis");
        if (!startupCheck(checks, this::redisPing, "redis")) {
            throw new RedisUnavailable("Redis readiness check failed");
        }
        validateLockCapabilities();
    }

    /**
     * Python {@code rm_sysctx.start()}: the RM context shares (does not own) Redis and the DB, so its start is
     * the readiness probes and the lock capability check only.
     */
    private void startRmContext(ThreadPoolExecutor checks) {
        if (!startupCheck(checks, this::dbReady, "database")) {
            throw new DatabaseUnavailable("database readiness check failed");
        }
        if (!startupCheck(checks, this::redisPing, "redis")) {
            throw new RedisUnavailable("Redis readiness check failed");
        }
        validateLockCapabilities();
    }

    /** Tables of the SM context, in the Python order. */
    private static List<TableDefinition> tableDefinitions() {
        return List.of(
            ConfigStoreModule.SERVICE_CONFIG_TEMPLATE_TABLE_DEF,
            ContainerSpec.SERVICE_CONFIG_CONTAINER_TABLE_DEF,
            ConfigStoreModule.ROUTING_SCOPE_TABLE_DEF,
            LinkBindingState.LINK_BINDING_STATE_TABLE_DEF);
    }

    /**
     * Python {@code _validate_lock_capabilities}: agent-runtime passes no lock backend, so a multi-replica
     * deployment ({@code deploy_replicas > 1}) is rejected exactly like in Python.
     */
    private void validateLockCapabilities() {
        if (resources.settings().deployReplicas() <= 1) {
            return;
        }
        throw new LockBackendUnavailable("multi-replica deployment requires a distributed lock backend");
    }

    private void logStartSummary() {
        AgentRuntimeConfig arc = resources.arc();
        LinkMTLSConfig linkMtls = resources.linkMtls();
        boolean llmEnabled = !isEmpty(arc.evalLlmBaseUrl()) && !isEmpty(arc.evalLlmModel());
        LOG.info("config summary: mode={} deploy_mode={} namespace={} sweep={}s autoscale={}s reclaim={}s "
                + "watch={}s reconcile={}s default_session_ttl={}s eval_sample={}s eval={}s eval_llm={} "
                + "kubeconfig={}",
            arc.mode(), arc.deployMode(), arc.defaultNamespace(), arc.sweepInterval(), arc.autoscaleInterval(),
            arc.reclaimInterval(), arc.watchInterval(), arc.reconcileInterval(), arc.defaultSessionTtl(),
            arc.evalSampleInterval(), arc.evalInterval(), llmEnabled ? "enabled" : "disabled",
            isEmpty(arc.kubeconfig()) ? "in-cluster" : "set");
        LOG.info("agent-runtime started: instance={} mode={} port={}", instanceId, arc.mode(),
            resources.settings().port());
        MTLSDeploymentIdentity identity = linkMtls.identity();
        LOG.info("link mTLS: mode={} mtls_deployment_id={} mtls_binding_id={} epoch={}",
            linkMtls.mode().value(),
            identity != null ? identity.mtlsDeploymentId() : "-",
            identity != null ? identity.mtlsBindingId() : "-",
            identity != null ? String.valueOf(identity.mtlsBindingEpoch()) : "-");
    }

    private void doStop() {
        // Best effort step by step: a failing component only leaves a trace and does not block the rest (leaked
        // connections are harder to diagnose during rolling restarts than a single error). Order: jobs (stop
        // scheduling first) -> k8s -> rm -> sm (sm owns the lifecycle of the shared redis/db).
        for (JobRunner job : jobs) {
            try {
                job.stop();
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception" in the stop cascade
                LOG.error("job stop failed: {}", job, exc);
            }
        }
        jobs = new ArrayList<>();
        if (telemetryLoop != null) {
            telemetryLoop.shutdownNow();
            awaitQuietly(telemetryLoop, "telemetry flush task failed on cancel");
            telemetryLoop = null;
        }
        if (reindexTask != null) {
            reindexTask.cancel(true);
            reindexExecutor.shutdownNow();
            awaitQuietly(reindexExecutor, "rm scope reindex task failed on cancel");
            reindexTask = null;
            reindexExecutor = null;
        }
        // Final drain: push the buffer remainder to Redis before shutdown (failures only leave a trace; delayed
        // counts are harmless)
        ThreadPoolExecutor worker = telemetryWorker != null ? telemetryWorker
            : newSingleWorker("eval-telemetry-flush-worker");
        try {
            runWithTimeout(worker, this::flushTelemetryOnce, Collector.FLUSH_TIMEOUT_SEC);
        } catch (TimeoutException | ExecutionException | RejectedExecutionException exc) {
            LOG.error("final telemetry drain failed", exc);
        } catch (InterruptedException exc) {
            LOG.error("final telemetry drain failed", exc);
            Thread.currentThread().interrupt();
        } finally {
            worker.shutdownNow();
            telemetryWorker = null;
        }
        try {
            resources.k8s().close();
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception" in the stop cascade
            LOG.error("kubernetes client close failed", exc);
        }
        // The RM context owns no resource: its stop has nothing to release.
        try {
            stopResources(false);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception" in the stop cascade
            LOG.error("sm sysctx stop failed", exc);
        }
        LOG.info("agent-runtime stopped: instance={}", instanceId);
    }

    /**
     * Python {@code _stop_resources}: reverse cleanup of the acquired resources. Redis is a Spring-managed
     * connection factory and is closed by the container; the DB is disconnected here when owned.
     */
    private void stopResources(boolean suppressErrors) {
        RuntimeException first = null;
        if (activeResources.contains("db") && ownsResources) {
            try {
                resources.db().disconnect();
            } catch (RuntimeException exc) {
                // Continue the reverse cleanup (Python catches BaseException here)
                LOG.error("resource cleanup failed: resource=db", exc);
                first = exc;
            }
        }
        activeResources.clear();
        if (first != null && !suppressErrors) {
            throw first;
        }
    }

    // -------------------------------------------------------------- readiness

    /**
     * Current readiness of every configured process resource ({@code db}, {@code redis}; {@code kubernetes},
     * {@code lock} and {@code cache} are not configured on this context and stay {@code null}) plus
     * {@code ready}.
     *
     * @return the statuses
     */
    public Map<String, Object> readiness() {
        Map<String, Object> statuses = new LinkedHashMap<>();
        statuses.put("db", null);
        statuses.put("redis", null);
        statuses.put("kubernetes", null);
        statuses.put("lock", null);
        statuses.put("cache", null);
        ThreadPoolExecutor worker = newSingleWorker("sysctx-readiness");
        try {
            statuses.put("db", probe(worker, this::dbReady));
            statuses.put("redis", probe(worker, this::redisPing));
        } finally {
            worker.shutdownNow();
        }
        boolean ready = statuses.values().stream().noneMatch(Boolean.FALSE::equals);
        statuses.put("ready", ready);
        return statuses;
    }

    private Boolean probe(ThreadPoolExecutor worker, Supplier<Boolean> check) {
        try {
            return startupCheck(worker, check, "probe");
        } catch (RuntimeException exc) {
            // Readiness reports failures instead of raising (Python "except Exception")
            LOG.debug("readiness probe failed", exc);
            return false;
        }
    }

    private boolean dbReady() {
        DbHandler db = resources.db();
        if (db instanceof SQLAlchemyHandler handler) {
            handler.getJdbcTemplate().queryForObject("SELECT 1", Integer.class);
            return true;
        }
        return false;
    }

    private boolean redisPing() {
        String pong = resources.redis().execute((RedisCallback<String>) connection -> connection.ping());
        return pong == null || !pong.isEmpty();
    }

    /** Readiness probe with an upper bound (a timeout raises, fail-fast rather than fail-hang). */
    private boolean startupCheck(ThreadPoolExecutor worker, Supplier<Boolean> check, String resource) {
        Future<Boolean> future = worker.submit(check::get);
        try {
            return Boolean.TRUE.equals(future.get((long) (STARTUP_CHECK_TIMEOUT_SEC * 1000), TimeUnit.MILLISECONDS));
        } catch (TimeoutException exc) {
            future.cancel(true);
            throw new IllegalStateException(resource + " readiness check timed out after "
                + STARTUP_CHECK_TIMEOUT_SEC + "s", exc);
        } catch (ExecutionException exc) {
            Throwable cause = exc.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(resource + " readiness check failed", cause);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new IllegalStateException(resource + " readiness check interrupted", exc);
        }
    }

    // -------------------------------------------------------------- background tasks

    /** One round of the per-replica telemetry flush loop (route/acquire counters -> Redis, 5 s batches). */
    private void telemetryFlushRound() {
        try {
            runWithTimeout(telemetryWorker, this::flushTelemetryOnce, Collector.FLUSH_TIMEOUT_SEC);
        } catch (TimeoutException | ExecutionException | RejectedExecutionException exc) {
            LOG.error("telemetry flush failed, retry next round", exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        }
    }

    /** One drain of the counter buffer into Redis ({@code _flush_telemetry_once}; package-private for tests). */
    void flushTelemetryOnce() {
        Map<String, Map<String, Long>> drained = modules.evalTelemetry().drain();
        for (Map.Entry<String, Map<String, Long>> item : drained.entrySet()) {
            if (item.getValue() != null && !item.getValue().isEmpty()) {
                modules.evalState().bumpCounters(item.getKey(), item.getValue());
            }
        }
    }

    /**
     * RM scope index backfill (background, one-off; {@code AGENT_RUNTIME_RM_SCOPE_REINDEX}).
     * <ul>
     * <li>{@code auto} (default): scan only without the completion marker, each Redis pays once;</li>
     * <li>{@code off}: never scan (the index is self-built by config_sync pushes - <b>on an existing database
     * autoscale/reclaim see no scope before the first config_sync</b>; only use it when the index is known to
     * exist or the database is too large to scan);</li>
     * <li>{@code force}: rescan unconditionally (operators repairing index drift).</li>
     * </ul>
     */
    private void reindexRmScopes() {
        String mode = resources.arc().rmScopeReindex();
        if ("off".equals(mode)) {
            LOG.info("rm scope reindex skipped (AGENT_RUNTIME_RM_SCOPE_REINDEX=off)");
            return;
        }
        int count;
        try {
            count = modules.rmFacade().state().reindexScopes("force".equals(mode));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": a failed backfill does not affect the steady-state enumeration
            // of the scopes already indexed
            LOG.error("rm scope reindex failed (steady-state enumeration still reads the index set; retry on "
                + "next start or set AGENT_RUNTIME_RM_SCOPE_REINDEX=force)", exc);
            return;
        }
        if (count < 0) {
            LOG.debug("rm scope reindex not needed (already seeded)");
        }
    }

    // -------------------------------------------------------------- helpers

    private static void runWithTimeout(ThreadPoolExecutor worker, Runnable task, double timeoutSec)
        throws TimeoutException, ExecutionException, InterruptedException {
        Future<?> future = worker.submit(task);
        try {
            future.get((long) (timeoutSec * 1000), TimeUnit.MILLISECONDS);
        } catch (TimeoutException exc) {
            future.cancel(true);
            throw exc;
        }
    }

    /**
     * One worker thread with a small bounded queue. A hand-off queue (SynchronousQueue) with one thread rejects a
     * submit that races the previous task's completion (the worker is not yet polling), so sequential calls
     * (db probe then redis probe) could fail startup at random.
     */
    private static ThreadPoolExecutor newSingleWorker(String name) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(WORKER_QUEUE_CAPACITY), new NamedThreadFactory(name));
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static void awaitQuietly(ThreadPoolExecutor executor, String message) {
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                LOG.warn("{}: still running after cancel", message);
            }
        } catch (InterruptedException exc) {
            LOG.error(message, exc);
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    /**
     * Returns the instance id when started, for diagnostics that only need it while serving.
     *
     * @return the instance id when running, empty otherwise
     */
    public Optional<String> runningInstanceId() {
        return running ? Optional.of(instanceId) : Optional.empty();
    }

    /** Named daemon threads for the context's own executors. */
    private static final class NamedThreadFactory implements ThreadFactory {
        private final String prefix;

        private final AtomicInteger counter = new AtomicInteger();

        NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
