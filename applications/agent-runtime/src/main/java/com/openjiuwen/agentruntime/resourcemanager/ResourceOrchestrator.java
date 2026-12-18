/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.AgentRuntimeConfig;
import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.MaxPodsReached;
import com.openjiuwen.agentruntime.PodsStartingUp;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.evaluation.ScopeTelemetryBuffer;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import io.fabric8.kubernetes.client.KubernetesClientException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/resource_manager/orchestrator.py (class ResourceOrchestrator).
 *
 * <p>RM business orchestration (no mutable in-process state; the pool state lives in Redis, the physical
 * state is whatever K8s says). Module constants live in {@link Orchestrator}.
 *
 * @since 2026-12-18
 */
@Component
public class ResourceOrchestrator {

    private static final Logger LOG = LoggerFactory.getLogger(ResourceOrchestrator.class);

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private static final long MILLIS_PER_SECOND = 1000L;

    private static final int HTTP_NOT_FOUND = 404;

    private static final int IDEM_LOG_PREFIX = 80;

    private static final String DEFAULT_SSE_PATH = "/sse";

    private static final String ROUTING = "routing";

    /** Plain Jackson mapper (no non-ASCII escaping, same short escapes as Python json for control chars). */
    private static final ObjectMapper PLAIN_JSON = new ObjectMapper();

    /** RM Redis state facade (public for parity with Python's {@code orchestrator.state}). */
    public final ResourceState state;

    /** Pod client (K8s / subprocess / fake). */
    public final K8sPodClient k8s;

    /** Per-scope evaluation counters; {@code null} = none (old tests). */
    public final ScopeTelemetryBuffer telemetry;

    /** Link mTLS configuration used to build agent-server URLs. */
    public final LinkMTLSConfig linkMtls;

    /** Deploy mode: {@code full} or {@code routing} ({@code AGENT_RUNTIME_DEPLOY_MODE}). */
    public final String deployMode;

    /** In-process SM facade used for evictions on deregister; {@code null} = none (old tests). */
    public final SessionManagerFacade smFacade;

    private final Clock clock;

    /*
     * Timing knobs of the acquire/follower loops. They start at the module constants of {@link Orchestrator};
     * tests in this package lower them the way the Python tests monkeypatch the module constants.
     */
    double deployWaitOnBusy = Orchestrator.DEPLOY_WAIT_ON_BUSY;

    double followerProgressLogSec = Orchestrator.FOLLOWER_PROGRESS_LOG_SEC;

    int noConfigMaxLoops = Orchestrator.NO_CONFIG_MAX_LOOPS;

    double noConfigBackoffSec = Orchestrator.NO_CONFIG_BACKOFF_SEC;

    /**
     * Spring constructor (Python wiring in {@code main._bind_modules}).
     *
     * @param rmState RM Redis state
     * @param k8s Pod client
     * @param arc agent runtime configuration ({@code deploy_mode})
     * @param telemetry per-scope evaluation counters, may be absent
     * @param linkMtlsConfig link mTLS configuration, may be absent ({@code LinkMTLSConfig.fromEnv()} then)
     * @param smFacade SM facade, may be absent
     * @param clock wall clock for {@code now_ts()}
     */
    @Autowired
    public ResourceOrchestrator(
        ResourceState rmState,
        K8sPodClient k8s,
        AgentRuntimeConfig arc,
        ObjectProvider<ScopeTelemetryBuffer> telemetry,
        ObjectProvider<LinkMTLSConfig> linkMtlsConfig,
        ObjectProvider<SessionManagerFacade> smFacade,
        Clock clock) {
        this(rmState, k8s,
            new Options(telemetry.getIfAvailable(), linkMtlsConfig.getIfAvailable(), arc.deployMode(),
                smFacade.getIfAvailable()),
            clock);
    }

    /**
     * Python {@code ResourceOrchestrator(rm_state, k8s)} with every keyword argument at its default.
     *
     * @param rmState RM Redis state
     * @param k8s Pod client
     */
    public ResourceOrchestrator(ResourceState rmState, K8sPodClient k8s) {
        this(rmState, k8s, Options.defaults(), Clock.systemUTC());
    }

    /**
     * Explicit constructor (Python keyword arguments).
     *
     * @param rmState RM Redis state
     * @param k8s Pod client
     * @param options keyword options
     * @param clock wall clock for {@code now_ts()}
     */
    public ResourceOrchestrator(ResourceState rmState, K8sPodClient k8s, Options options, Clock clock) {
        this.state = Objects.requireNonNull(rmState, "rmState");
        this.k8s = Objects.requireNonNull(k8s, "k8s");
        this.telemetry = options.telemetry();
        this.linkMtls = options.linkMtlsConfig() != null ? options.linkMtlsConfig() : LinkMTLSConfig.fromEnv();
        this.deployMode = options.deployMode() == null ? "full" : options.deployMode();
        this.smFacade = options.smFacade();
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Keyword options of the Python constructor.
     *
     * @param telemetry ScopeTelemetryBuffer (evaluation counters; {@code null} = old tests)
     * @param linkMtlsConfig link mTLS config, {@code null} = {@code LinkMTLSConfig.fromEnv()}
     * @param deployMode {@code full} | {@code routing} ({@code AGENT_RUNTIME_DEPLOY_MODE}), {@code null} = full
     * @param smFacade SessionManagerFacade (used for evictions on deregister; {@code null} = old tests)
     * @since 2026-12-18
     */
    public record Options(ScopeTelemetryBuffer telemetry, LinkMTLSConfig linkMtlsConfig, String deployMode,
        SessionManagerFacade smFacade) {

        /**
         * Python defaults: no telemetry, link mTLS from env, {@code full} mode, no SM facade.
         *
         * @return the default options
         */
        public static Options defaults() {
            return new Options(null, null, "full", null);
        }
    }

    /**
     * Result of {@link #deployAndRegister} (Python tuple {@code (pod_id, sse_url)}).
     *
     * @param podId deployed Pod id
     * @param podSseUrl SSE URL of the Pod
     * @since 2026-12-18
     */
    public record DeployedPod(String podId, String podSseUrl) {
    }

    /** External Pod probe/addressing contract derived from scope:config (Python dict). */
    private record ExternalContract(int ssePort, String healthPath, String ssePath, String namespace,
        String deployVer) {
    }

    /** Result of one adoption (Python tuple {@code (ok, sse_url)}). */
    private record AdoptResult(boolean ok, String sseUrl) {
    }

    // -------------------------------------------------------------- acquire

    /**
     * {@link #acquire(String, Map, Map, String)} without a request id.
     *
     * @param scopeId scope id
     * @param podSpec pod spec
     * @param poolConfig pool config
     * @return {@code {pod_id, pod_sse_url}}
     */
    public Map<String, String> acquire(String scopeId, Map<String, Object> podSpec,
        Map<String, Object> poolConfig) {
        return acquire(scopeId, podSpec, poolConfig, "");
    }

    /**
     * Called by SM when every existing Pod is full: scales out by +1. Returns {@code {pod_id, pod_sse_url}}.
     *
     * <p>Idempotent: a retry with the same request_id replays the cached result and never deploys twice.
     *
     * @param scopeId scope id
     * @param podSpec pod spec
     * @param poolConfig pool config
     * @param requestId request id (idempotency key, may be empty)
     * @return {@code {pod_id, pod_sse_url}}
     * @throws MaxPodsReached when the scope reached max_pods (or the external pool is exhausted)
     * @throws DeployFailed when the deploy failed or the scope config is missing
     * @throws PodsStartingUp when the follower waiting room is full or timed out
     */
    public Map<String, String> acquire(String scopeId, Map<String, Object> podSpec,
        Map<String, Object> poolConfig, String requestId) {
        String rid = requestId == null ? "" : requestId;
        if (!rid.isEmpty()) {
            Optional<Map<String, String>> cached = idemGet(rid);
            if (cached.isPresent()) {
                LOG.info("acquire idempotent replay: request={}", rid);
                return cached.get();
            }
        }

        final long t0 = System.nanoTime();
        int noConfigLoops = 0;
        String outcome = "";
        final String deployVer = Orchestrator.deployVer(podSpec);

        // First-seen scope: cache the pool parameters + pod_spec (used by autoscale replenishment deploys)
        if (!state.hasScopeConfig(scopeId)) {
            Map<String, Object> mapping = new LinkedHashMap<>();
            mapping.put("min_idle_pods", intOf(poolConfig, "min_idle_pods", 0));
            mapping.put("max_pods", intOf(poolConfig, "max_pods", 1));
            mapping.put("pod_ttl", intOf(poolConfig, "pod_ttl", 300));
            mapping.put("session_ttl", intOf(poolConfig, "session_ttl", 600));
            mapping.put("pod_concurrency", intOf(poolConfig, "pod_concurrency", 1));
            mapping.put("deploy_ver", deployVer);
            mapping.put("pod_spec_json", JsonColumnCodec.dumps(podSpec));
            state.saveScopeConfig(scopeId, mapping);
        }

        try {
            while (true) {
                String token = UUID.randomUUID().toString().replace("-", "");
                List<String> ret = state.acquire(scopeId, deployVer, token);
                String action = !ret.isEmpty() ? ret.get(0) : "no_config";
                String podId = ret.size() > 1 ? ret.get(1) : "";
                String sseUrl = ret.size() > 2 ? ret.get(2) : "";

                if ("reuse".equals(action)) {
                    Map<String, String> result = podResult(podId, sseUrl);
                    outcome = "reuse pod=" + podId;
                    if (!rid.isEmpty()) {
                        idemPut(rid, result);
                    }
                    return result;
                }

                if ("max_reached".equals(action)) {
                    state.clearDeployToken(scopeId, token);
                    outcome = "max_reached";
                    throw new MaxPodsReached("scope " + scopeId + " reached max_pods");
                }

                if ("no_config".equals(action)) {
                    // After a first-seen config write a re-run is enough (guaranteed above); a truly abnormal
                    // state (config key concurrently deleted / FLUSHDB / incomplete) must be bounded and backed
                    // off - otherwise a single request hot-spins forever, which shows up as "acquire hangs"
                    noConfigLoops += 1;
                    if (noConfigLoops >= noConfigMaxLoops) {
                        throw new DeployFailed("scope " + scopeId + " has no pool config after "
                            + noConfigLoops + " attempts (config deleted or corrupt?)");
                    }
                    if (noConfigLoops > 1) {
                        LOG.warn("acquire no_config retry: scope={} attempt={}/{}",
                            scopeId, noConfigLoops, noConfigMaxLoops);
                    }
                    sleepSeconds(noConfigBackoffSec);
                    continue;
                }

                // action == need_deploy: leader-elected serial deploy
                if (ROUTING.equals(deployMode)) {
                    // The routing supply mode never deploys: reaching this point means the warm pool is empty
                    // and max_pods is not reached - the external supply capacity is exhausted, fail fast (the
                    // clear-placeholder-on-error red line holds; the deploy lock / follower waiting room
                    // semantics are not entered)
                    state.clearDeployToken(scopeId, token);
                    outcome = "routing_exhausted";
                    throw new MaxPodsReached("scope " + scopeId + " external pool exhausted "
                        + "(routing mode); register more pods");
                }
                String lockKey = state.k.lockDeploy(scopeId);
                String lockToken = "deploy-" + token;
                if (!state.tryLock(lockKey, Orchestrator.DEPLOY_LOCK_TTL, lockToken)) {
                    // Loser: clear the placeholder -> enter the follower waiting room (cap pc-1, overflow
                    // fails fast strictly) and reuse the leader's Pod directly once it registers - the RM
                    // never reads the SM capacity keys (gate ownership unchanged), which also fixes the
                    // cross-replica cold race waste of "the loser builds a second empty Pod" (see handoff
                    // section 11.1 open question)
                    state.clearDeployToken(scopeId, token);
                    Map<String, String> result = followLeader(scopeId, podSpec, poolConfig, rid);
                    outcome = "follower_reuse pod=" + result.getOrDefault("pod_id", "?");
                    if (!rid.isEmpty()) {
                        idemPut(rid, result);
                    }
                    return result;
                }
                DeployedPod deployed;
                try {
                    deployed = deployAndRegister(scopeId, podSpec, deployVer, token, false);
                } finally {
                    // Runs on the cancellation path too (Python finally after CancelledError)
                    Orchestrator.runUninterruptibly(() -> state.unlock(lockKey, lockToken));
                }

                Map<String, String> result = podResult(deployed.podId(), deployed.podSseUrl());
                outcome = "deployed pod=" + deployed.podId();
                if (!rid.isEmpty()) {
                    idemPut(rid, result);
                }
                return result;
            }
        } finally {
            // One result line per acquire (failure paths included; the real cause chain is logged by the
            // handler / followLeader)
            LOG.info("acquire done: scope={} request={} outcome={} duration_ms={}",
                scopeId, rid.isEmpty() ? "-" : rid, outcome.isEmpty() ? "error" : outcome, elapsedMs(t0));
            if (telemetry != null) {
                // Normalised first word (reuse/deployed/follower_reuse/max_reached; on error paths the outcome
                // is empty -> "error"); the buffer maps it to the HASH field
                telemetry.observeAcquire(scopeId, outcome.isEmpty() ? "error" : outcome.split("\\s+")[0]);
            }
        }
    }

    /**
     * Follower waiting room of deploy lock losers: waits for the leader's Pod to register and reuses it.
     *
     * <p>Design decision (M8, discussion in e2e-test-cases section 8.2 / handoff section 11.1):
     * <ul>
     * <li>admission = atomic gate (ZSET+deadline), capacity {@code pod_concurrency - 1} - exactly the slots
     * left on the new Pod besides the leader session; <b>overflow fails fast strictly</b>;</li>
     * <li>the wait is bounded (ready_timeout + margin); leader failure (lock free and no progress) -> the
     * follower <b>does not take over</b> and fails directly (same image, same environment will most likely
     * fail too);</li>
     * <li>a newly registered Pod (progress) is returned, isomorphic to the reuse branch - SM just re-runs its
     * arbitration, the RM never reads SM capacity keys (red line intact).</li>
     * </ul>
     *
     * @param scopeId scope id
     * @param podSpec pod spec
     * @param poolConfig pool config
     * @param requestId follower id (request id)
     * @return {@code {pod_id, pod_sse_url}}
     */
    Map<String, String> followLeader(String scopeId, Map<String, Object> podSpec, Map<String, Object> poolConfig,
        String requestId) {
        final int pc = Math.max(intOf(poolConfig, "pod_concurrency", 1), 1);
        final int maxFollowers = pc - 1;
        Object rawReadyTimeout = podSpec == null ? null : podSpec.get("ready_timeout");
        final int readyTimeout = PyCompat.truthy(rawReadyTimeout)
            ? toPyInt(rawReadyTimeout) : K8s.DEFAULT_READY_TIMEOUT;
        final long now = nowTs();
        boolean admitted = state.tryAddDeployFollower(scopeId, requestId, maxFollowers,
            now + readyTimeout + Orchestrator.FOLLOWER_WAIT_MARGIN, now);
        if (!admitted) {
            LOG.warn("follower waiting room full: scope={} follower={} max_followers={}",
                scopeId, requestId, maxFollowers);
            throw new PodsStartingUp("scope " + scopeId + " deploy followers full (" + maxFollowers
                + "); retry after leader registers");
        }

        Set<String> podsBefore = new HashSet<>(state.podIds(scopeId));
        final double deadline = monotonic() + readyTimeout + Orchestrator.FOLLOWER_WAIT_MARGIN;
        String lockKey = state.k.lockDeploy(scopeId);
        LOG.info("follower waiting for leader deploy: scope={} follower={} max_followers={} ready_timeout={} "
                + "wait_cap_s={}",
            scopeId, requestId, maxFollowers, readyTimeout, readyTimeout + Orchestrator.FOLLOWER_WAIT_MARGIN);
        final double started = monotonic();
        double waitedLogAt = started;
        try {
            while (true) {
                sleepSeconds(deployWaitOnBusy);
                double nowMono = monotonic();
                if (nowMono - waitedLogAt >= followerProgressLogSec) {
                    // Progress line at INFO: ready_timeout is up to 300s, and this wait must not be a log gap
                    // at INFO (a deploy storm is exactly the window that needs observation most)
                    LOG.info("follower still waiting: scope={} follower={} waited_s={}",
                        scopeId, requestId, String.format(Locale.ROOT, "%.0f", nowMono - started));
                    waitedLogAt = nowMono;
                }
                List<String> newPods = new ArrayList<>();
                for (String pod : state.podIds(scopeId)) {
                    if (!podsBefore.contains(pod)) {
                        newPods.add(pod);
                    }
                }
                if (!newPods.isEmpty()) {
                    for (String pod : newPods) {
                        Map<String, String> info = state.podInfo(pod);
                        String podSseUrl = info.get("pod_sse_url");
                        if (podSseUrl != null && !podSseUrl.isEmpty()) {
                            // Busy accounting aligned with the reuse branch of LUA_ACQUIRE: a hot standby Pod
                            // registered by the leader with idle_flag=True turns busy once taken over and must
                            // leave the idle pool - otherwise autoscale counts the busy Pod as warm and
                            // min_idle is never rebuilt (2026-09-17 field record: follower_reuse leak -> the
                            // pool got stuck at one busy Pod with no replenishment for a long time).
                            // Idempotent: a no-op when a request-driven leader (idle_flag=False) registered.
                            state.popIdle(pod, scopeId);
                            LOG.info("acquire follower reuses leader pod: scope={} pod={} follower={}",
                                scopeId, pod, requestId);
                            return podResult(pod, podSseUrl);
                        }
                    }
                    // A new Pod is in the pool but its info is not visible yet (this window does not exist
                    // inside the atomic script; defensive fallback): counts as progress, skip the failure
                    // checks and wait for the next round
                    continue;
                }
                if (!state.lockHeld(lockKey)) {
                    LOG.warn("follower aborts, leader deploy aborted: scope={} follower={} waited_s={}",
                        scopeId, requestId, String.format(Locale.ROOT, "%.1f", nowMono - started));
                    throw new DeployFailed("scope " + scopeId + " leader deploy aborted; follower aborts");
                }
                if (nowMono >= deadline) {
                    LOG.warn("follower wait timeout: scope={} follower={} waited_s={} ready_timeout={}",
                        scopeId, requestId, readyTimeout + Orchestrator.FOLLOWER_WAIT_MARGIN, readyTimeout);
                    throw new PodsStartingUp("scope " + scopeId + " follower wait timeout ("
                        + (readyTimeout + Orchestrator.FOLLOWER_WAIT_MARGIN) + "s)");
                }
            }
        } finally {
            // Double-clear discipline of error paths: the follower member must leave (otherwise it occupies
            // one of the pc-1 slots); crash leftovers are covered by the gate's ZREMRANGEBYSCORE(deadline).
            // Runs on the cancellation path too (Python finally after CancelledError).
            Orchestrator.runUninterruptibly(() -> state.removeDeployFollower(scopeId, requestId));
        }
    }

    /**
     * create + wait Ready + REGISTER. On any failure: clear the placeholder + delete the physical Pod, then
     * rethrow.
     *
     * <p>The red line includes cancellation (graceful shutdown interrupts in-flight autoscale/route ticks):
     * a placeholder leak blocks the pool forever (real environment 2026-08-26: two shutdowns leaked one warm
     * placeholder each -> max_pods falsely full). REGISTER is inside the protection too - a failed
     * registration step (Redis jitter / cancellation) that does not clear the placeholder inflates max_pods
     * the same way. Physical cleanup: a failed/cancelled k8s.deploy may leave a created Pod in the cluster (the
     * DeployFailed contract carries pod_id/namespace), deleted here as a fallback against orphans; <b>when the
     * register step fails the exception carries no pod_id - the info already at hand is used for the
     * delete</b> (the physical Pod is created and Ready; if not deleted it becomes an orphan outside pods:all:
     * watch/reconcile only reconcile Redis -> K8s one way, nobody claims it and it accumulates unbounded).
     *
     * @param scopeId scope id
     * @param podSpec pod spec
     * @param deployVer deploy fingerprint
     * @param deployToken deploying placeholder token
     * @param idleFlag true = register as hot standby (idle pool)
     * @return deployed Pod id and SSE URL
     * @throws DeployFailed when any step fails (other errors are mapped to DeployFailed)
     */
    public DeployedPod deployAndRegister(String scopeId, Map<String, Object> podSpec, String deployVer,
        String deployToken, boolean idleFlag) {
        final long t0 = System.nanoTime();
        PodDeployInfo info = null;
        String sseUrl;
        try {
            info = k8s.deploy(podSpec);
            Map<String, Object> norm = Containers.normalizePodSpec(podSpec);
            Map<String, Object> main = asStringMap(norm.get("main_container"));
            // Ports of Pods deployed by subprocess are allocated dynamically (several local processes cannot
            // share the template port); deploy returns the actually published port published_port; always 0
            // in K8s mode -> fall back to the template port.
            int ssePort = info.publishedPort() != 0 ? info.publishedPort() : Containers.mainSsePort(main);
            Object ssePath = podSpec.get("sse_path");
            sseUrl = linkMtls.agentserverUrl(info.podId(), info.namespace(), ssePort,
                PyCompat.truthy(ssePath) ? PyCompat.str(ssePath) : DEFAULT_SSE_PATH, info.podIp());
            state.registerPod(info.podId(), scopeId, sseUrl, info.podIp(), info.namespace(), deployVer,
                deployToken, idleFlag, nowTs(), ssePort, Containers.mainHealthPath(main), false);
        } catch (RuntimeException | Error exc) {
            // Mirrors Python "except BaseException": the placeholder cleanup red line includes cancellation;
            // every unchecked throwable is handled and rethrown (or mapped) below.
            throw handleDeployFailure(scopeId, deployToken, info, exc, t0);
        }
        LOG.info("deployed pod: scope={} pod={} ip={} namespace={} idle_flag={} url={} duration_ms={}",
            scopeId, info.podId(), info.podIp(), info.namespace(), idleFlag ? "True" : "False", sseUrl,
            elapsedMs(t0));
        return new DeployedPod(info.podId(), sseUrl);
    }

    /**
     * Error path of {@link #deployAndRegister}: clears the placeholder, deletes the orphan Pod and returns the
     * exception to throw (DeployFailed and cancellations as they are, everything else mapped to DeployFailed).
     * JVM {@link Error}s are rethrown directly after the cleanup.
     */
    private RuntimeException handleDeployFailure(String scopeId, String deployToken, PodDeployInfo info,
        Throwable exc, long t0) {
        // A cancelled (interrupted) thread cannot issue Redis/K8s calls: the client aborts them at once. Python's
        // cleanup awaits still run after CancelledError, so clear the flag for the cleanup and restore it after.
        final boolean interruptFlag = Thread.interrupted();
        final boolean cancelled = exc instanceof CancellationException || interruptFlag;
        try {
            cleanupAbortedDeploy(scopeId, deployToken, info, exc);
        } finally {
            if (interruptFlag) {
                Thread.currentThread().interrupt();
            }
        }
        if (exc instanceof DeployFailed deployFailed) {
            LOG.warn("deploy failed: scope={} duration_ms={} detail={}",
                scopeId, elapsedMs(t0), deployFailed.getMessage());
            return deployFailed;
        }
        if (cancelled) {
            LOG.warn("deploy cancelled (shutdown?), token cleared: scope={} duration_ms={}",
                scopeId, elapsedMs(t0));
            if (exc instanceof Error error) {
                throw error;
            }
            return (RuntimeException) exc;
        }
        if (exc instanceof Error error) {
            // JVM errors (OOM, linkage) are not mapped to DeployFailed; the cleanup above already ran
            throw error;
        }
        LOG.error("deploy error (mapped to DeployFailed): scope={} duration_ms={}",
            scopeId, elapsedMs(t0), exc);
        return new DeployFailed("deploy error for scope " + scopeId + ": " + Objects.toString(exc.getMessage(), ""),
            null, exc);
    }

    /** Cleanup half of the deploy error path: clear the placeholder, then delete the orphan Pod. */
    private void cleanupAbortedDeploy(String scopeId, String deployToken, PodDeployInfo info, Throwable exc) {
        try {
            state.clearDeployToken(scopeId, deployToken);
        } catch (RuntimeException cleanupExc) {
            // A failed cleanup must not mask the original exception
            LOG.error("clear deploying token failed during aborted deploy: scope={} token={}",
                scopeId, deployToken, cleanupExc);
        }
        String orphan = firstNonEmpty(exceptionAttr(exc, "podId"), info != null ? info.podId() : "");
        String orphanNs = firstNonEmpty(exceptionAttr(exc, "namespace"),
            firstNonEmpty(info != null ? info.namespace() : "", "default"));
        if (!orphan.isEmpty()) {
            try {
                k8s.delete(orphan, orphanNs);
            } catch (RuntimeException deleteExc) {
                // Best effort; orphans are left to the operator cleanup
                LOG.error("orphan pod cleanup failed: pod={}", orphan, deleteExc);
            }
        }
    }

    // -------------------------------------------------------------- idle_consider

    /**
     * The scope has no session left on the Pod -> move it to the idle warm pool (idempotent).
     *
     * @param podId Pod id
     * @param scopeId scope id
     * @return {@code {transitioned_to_idle: bool}}
     */
    public Map<String, Boolean> idleConsider(String podId, String scopeId) {
        boolean transitioned = state.release(podId, scopeId, nowTs());
        if (transitioned) {
            state.redis.opsForHash().put(state.k.podInfo(podId), "phase", "idle");
        }
        LOG.info("idle_consider: scope={} pod={} transitioned={}",
            scopeId, podId, transitioned ? "True" : "False");
        Map<String, Boolean> result = new LinkedHashMap<>();
        result.put("transitioned_to_idle", transitioned);
        return result;
    }

    // -------------------------------------------------------------- update_pool_config

    /**
     * {@link #updatePoolConfig(String, Map, Map)} without a pod spec.
     *
     * @param scopeId scope id
     * @param poolConfig pool config
     * @return {@code {updated: true}}
     */
    public Map<String, Boolean> updatePoolConfig(String scopeId, Map<String, Object> poolConfig) {
        return updatePoolConfig(scopeId, poolConfig, null);
    }

    /**
     * Active refresh from config_sync/refresh (scenario M): HSET overwrite (idempotent), effective immediately.
     *
     * <p>A class-A change carries pod_spec: deploy_ver / pod_spec_json are refreshed at the same time -> new
     * warm Pods replenished by autoscale use the new deploy fields. The mapping never contains generation - the
     * generation only increases monotonically via bump_generation and a config_sync push never resets it.
     * session_ttl goes into the config for the drain deadline computation and later readers.
     *
     * @param scopeId scope id
     * @param poolConfig pool config
     * @param podSpec pod spec of a class-A change, {@code null} for none
     * @return {@code {updated: true}}
     */
    public Map<String, Boolean> updatePoolConfig(String scopeId, Map<String, Object> poolConfig,
        Map<String, Object> podSpec) {
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("min_idle_pods", intOf(poolConfig, "min_idle_pods", 0));
        mapping.put("max_pods", intOf(poolConfig, "max_pods", 1));
        mapping.put("pod_ttl", intOf(poolConfig, "pod_ttl", 300));
        mapping.put("session_ttl", intOf(poolConfig, "session_ttl", 600));
        // Retirement marker (2026-11): set to 1 by config_sync spread 3 (a deleted scope is pushed with
        // min_idle=0); the normal pushes of spread 1 / refresh always set 0 (revival clears it). The reconcile
        // empty-shell reclaim only trusts this marker - <b>min_idle==0 must not be used instead</b>: an
        // on-demand scope in effect legitimately has min_idle=0 and zero Pods at rest; wrongly deleting its
        // config makes the next route's acquire get no_config and fail the cold start.
        mapping.put("retired", PyCompat.truthy(poolConfig == null ? null : poolConfig.get("retired")) ? 1 : 0);
        if (podSpec != null) {
            mapping.put("deploy_ver", Orchestrator.deployVer(podSpec));
            mapping.put("pod_spec_json", JsonColumnCodec.dumps(podSpec));
        }
        state.saveScopeConfig(scopeId, mapping);
        // ---- Sunset drain epoch stamp (2026-09-17 graceful drain):
        // after this push there are still registered Pods lagging in version (class-A sync) or generation
        // (refresh / routing exclusion bumped first)
        // -> they have been / will be softly removed from the candidate set; stamp drain_until = now +
        // session_ttl; meanwhile the capacity cap is +SURGE_MARGIN (reclaim postpones accordingly).
        // **An active epoch is not re-stamped** - the first cause (refresh bump / class-A version change)
        // fixes the window, later pushes that do not change ver/gen (class-B pure pool parameters) do not
        // extend it; a refresh during a drain is already stopped by the 409 gate. No lagging Pod -> no stamp
        // (an empty scope / class B must not activate the surge). Detection reads the registry, not the
        // candidate set, so it does not depend on the order relative to soft removal.
        if (state.drainUntil(scopeId).isEmpty() && state.hasLaggedPods(scopeId)) {
            int ttl = intOf(poolConfig, "session_ttl", 600);
            long deadline = nowTs() + ttl;
            state.setDrainUntil(scopeId, deadline, ttl + Orchestrator.DRAIN_SLACK_S);
            LOG.info("sunset drain epoch: scope={} drain_until={} window={}s "
                + "(lagged pods keep serving sessions until deadline)", scopeId, deadline, ttl);
        }
        LOG.info("update_pool_config: scope={} fields={}", scopeId,
            PyCompat.repr(new ArrayList<>(new TreeSet<>(mapping.keySet()))));
        Map<String, Boolean> result = new LinkedHashMap<>();
        result.put("updated", true);
        return result;
    }

    /**
     * Generation sunset of config_refresh (facade exit): scope generation +1, returns the new generation.
     *
     * <p>Effect: every existing Pod's generation lags behind the config -> LUA_ACQUIRE no longer reuses them,
     * _current_version_idle marks them stale (reclaim postpones by the drain window, autoscale rebuilds; the
     * drain epoch is stamped by the subsequent update_pool_config push).
     *
     * @param scopeId scope id
     * @return new generation
     */
    public int bumpGeneration(String scopeId) {
        int generation = state.bumpGeneration(scopeId);
        LOG.info("bump_generation: scope={} generation={}", scopeId, generation);
        return generation;
    }

    /**
     * Sunset intermediate-state check (pre-gate of config_refresh): registered Pods of the scope whose
     * generation lags behind the current config generation, sorted by pod_id.
     *
     * <p>The criterion is <b>generation</b>, not deploy_ver - refresh does not change config values, old
     * generation Pods sunset by the previous refresh can only be identified by generation (the version check
     * is blind to them). busy Pods draining and idle Pods waiting for reclaim both count; ghosts whose info is
     * already gone cannot be attributed and do not count. Both sides at the default ("") are considered equal -
     * a scope never refreshed sees zero behaviour change. Note the caller
     * (config_store._config_refresh_locked) filters out Pods still in the SM candidate set - old generation
     * Pods that re-entered the set through the race between the sunset ZREM and a concurrent follower
     * REGISTER are still legally serving, do not wait for them (2026-09-15 e2e: 409 collateral pathology).
     *
     * @param scopeId scope id
     * @return pending Pod ids, sorted
     */
    public List<String> sunsetPendingPods(String scopeId) {
        String current = Objects.toString(state.loadScopeConfig(scopeId).get("generation"), "");
        Set<String> declared = new HashSet<>(state.declaredNames(scopeId));
        List<String> pending = new ArrayList<>();
        for (String podId : state.podIds(scopeId)) {
            if (declared.contains(podId)) {
                // External Pods are generation-agnostic (routing mode): without the exemption an idle external
                // Pod is not in the SM candidate set, the caller's candidate filter cannot save it, and
                // refresh answers 409 forever
                continue;
            }
            Map<String, String> info = state.podInfo(podId);
            if (info.isEmpty()) {
                continue;
            }
            if (!Objects.toString(info.get("generation"), "").equals(current)) {
                pending.add(podId);
            }
        }
        pending.sort(null);
        return pending;
    }

    // -------------------------------------------------------------- cleanup

    /**
     * Operator bulk delete (disaster recovery / redeploy / orphan cleanup). Does not touch the Redis
     * orchestration state; deleted Pods are found by watch/reconcile (NotFound -> PURGE + notify_pod_dead),
     * and autoscale rebuilds min_idle_pods afterwards.
     *
     * @param namespace namespace, {@code null}/empty = the client's default namespace
     * @param labelSelector label selector, {@code null}/empty = {@link Models#POD_LABEL_SELECTOR}
     * @return number of deleted Pods
     * @throws InvalidParams in routing deploy mode
     */
    public int cleanup(String namespace, String labelSelector) {
        if (ROUTING.equals(deployMode)) {
            // In routing mode Pods are customer assets and the SA has no delete permission - a bulk delete
            // by label is neither reachable nor ever wanted; an explicit rejection beats list_pods hitting 403
            throw new InvalidParams("cleanup is disabled in routing deploy mode (pods are "
                + "customer-managed; deregister via deregister_pods instead)");
        }
        String ns = namespace == null || namespace.isEmpty() ? k8s.defaultNamespace() : namespace;
        String selector = labelSelector == null || labelSelector.isEmpty()
            ? Models.POD_LABEL_SELECTOR : labelSelector;
        List<PodInfo> pods;
        try {
            pods = k8s.listPods(ns, selector);
        } catch (RuntimeException exc) {
            // Namespace does not exist (404) -> nothing to clean, return 0 (aligned with "listing a missing ns
            // yields an empty list" under cluster-level credentials); 403 (RBAC denial) and others still fail
            // fast - silently returning zero would hide a misconfigured deployment. The status is read from
            // the exception so the local mode needs no Kubernetes client dependency.
            if (exceptionStatus(exc) == HTTP_NOT_FOUND) {
                pods = List.of();
            } else {
                throw exc;
            }
        }
        int cleaned = 0;
        for (PodInfo info : pods) {
            k8s.delete(info.podId(), ns);
            cleaned += 1;
            // Per-Pod trace: when a bulk delete is interrupted midway (a single delete failure propagates) we
            // can see how far it got; low-frequency operator action, no log flooding (k8s.delete's own
            // details are at DEBUG)
            LOG.info("cleanup deleted pod: pod={} namespace={}", info.podId(), ns);
        }
        LOG.warn("cleanup: namespace={} selector={} cleaned={}", ns, selector, cleaned);
        return cleaned;
    }

    // -------------------------------------------------------------- external supply (routing mode)

    /**
     * Derives the probe/addressing contract of external Pods from scope:config (routing mode).
     *
     * <p>Port/path are not part of the registration payload - the template is the agent-server runtime
     * contract (the customer StatefulSet must match it); a scope without a template (no pod_spec_json /
     * missing main_container) -> 400. The derived parameters are baked into pod:info at registration, so the
     * probe contract of existing external Pods does not drift with later template changes (same semantics as
     * class-A changes in full mode).
     */
    private ExternalContract externalContract(String scopeId) {
        Map<String, String> cfg = state.loadScopeConfig(scopeId);
        String podSpecJson = cfg.get("pod_spec_json");
        Object podSpec;
        try {
            podSpec = JsonColumnCodec.loads(podSpecJson == null || podSpecJson.isEmpty() ? "{}" : podSpecJson);
        } catch (IllegalArgumentException exc) {
            LOG.debug("pod_spec_json unparsable, treated as empty: scope={}", scopeId, exc);
            podSpec = Map.of();
        }
        Map<String, Object> spec = podSpec instanceof Map ? asStringMap(podSpec) : null;
        Object main = spec != null ? spec.get("main_container") : null;
        if (!(main instanceof Map)) {
            throw new InvalidParams("scope " + scopeId + " has no template (pod_spec missing); cannot "
                + "derive external pod probe contract \u2014 config_sync first");
        }
        Map<String, Object> mainMap = asStringMap(main);
        Object ssePath = spec.get("sse_path");
        Object ns = spec.get("namespace");
        String namespace = PyCompat.truthy(ns) ? PyCompat.str(ns) : "";
        return new ExternalContract(
            Containers.mainSsePort(mainMap),
            Containers.mainHealthPath(mainMap),
            PyCompat.truthy(ssePath) ? PyCompat.str(ssePath) : DEFAULT_SSE_PATH,
            namespace.isEmpty() ? k8s.defaultNamespace() : namespace,
            Objects.toString(cfg.get("deploy_ver"), ""));
    }

    /**
     * Adoption kernel of one external Pod: register into the pool once the HTTP probe passes (shared by
     * register and adopt).
     *
     * <p>Probe = GET http://{host}:{sse_port}{health_path} (the pure HTTP path of probe_pod_health, zero K8s
     * permissions - the customer environment grants no pods permission, this is the only liveness signal).
     * host doubles as pod_ip: baked into pod:info, health probing and SSE addressing share the source.
     */
    private AdoptResult adoptOne(String scopeId, String name, String host, ExternalContract contract) {
        boolean ok = k8s.probePodHealth(name, contract.namespace(), host, contract.ssePort(),
            contract.healthPath());
        if (!ok) {
            return new AdoptResult(false, "");
        }
        String sseUrl = linkMtls.agentserverUrl(name, contract.namespace(), contract.ssePort(),
            contract.ssePath(), host);
        state.registerPod(name, scopeId, sseUrl, host, contract.namespace(), contract.deployVer(), "", true,
            nowTs(), contract.ssePort(), contract.healthPath(), true);
        LOG.info("external pod adopted: scope={} pod={} host={} url={}", scopeId, name, host, sseUrl);
        return new AdoptResult(true, sseUrl);
    }

    /**
     * POST /api/session/register_pods (routing mode only).
     *
     * <p>Declarations are persisted (written before registering; not-ready / crash cases self-heal through
     * the adopt loop) + each Pod is probed: pass -> REGISTER(external=1, idle_flag=True) into the warm pool;
     * fail -> pending. Idempotent: already registered Pods are skipped (so an in-use Pod is never marked idle
     * by an idle_flag=1 replay); re-registering the same name = overwrite the declaration (host change
     * updates it).
     *
     * @param scopeId scope id
     * @param pods Pod declarations ({@code [{name, host}]}), may be {@code null}
     * @return {@code {scope_id, registered, already_registered, pending}}
     * @throws InvalidParams outside routing mode or on invalid input
     */
    public Map<String, Object> registerPods(String scopeId, List<?> pods) {
        if (!ROUTING.equals(deployMode)) {
            throw new InvalidParams("register_pods is only available in routing deploy mode "
                + "(AGENT_RUNTIME_DEPLOY_MODE=routing)");
        }
        if (scopeId == null || scopeId.isEmpty() || Util.keyUnsafe(scopeId) || scopeId.contains(":")) {
            throw new InvalidParams("invalid scope_id: " + PyCompat.repr(scopeId));
        }
        Map<String, String> entries = new LinkedHashMap<>();
        for (Object item : pods == null ? List.of() : pods) {
            Map<String, Object> record = item instanceof Map ? asStringMap(item) : Map.of();
            String name = pyStrOrEmpty(record.get("name")).strip();
            String host = pyStrOrEmpty(record.get("host")).strip();
            if (name.isEmpty() || host.isEmpty()) {
                throw new InvalidParams("each pods entry requires non-empty name and host, got "
                    + PyCompat.repr(item));
            }
            if (Util.keyUnsafe(name) || name.contains(":")) {
                throw new InvalidParams("pod name unsafe for redis keys: " + PyCompat.repr(name));
            }
            if (host.contains("/") || host.chars().anyMatch(Character::isWhitespace)) {
                throw new InvalidParams("host must be a bare hostname (no spaces/slashes): " + PyCompat.repr(host));
            }
            if (entries.containsKey(name)) {
                continue;
            }
            entries.put(name, host);
        }
        if (entries.isEmpty()) {
            throw new InvalidParams("pods must be a non-empty list");
        }
        ExternalContract contract = externalContract(scopeId);
        long now = nowTs();
        Map<String, String> declarations = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            declarations.put(entry.getKey(), declarationJson(entry.getValue(), now));
        }
        state.addDeclared(scopeId, declarations);
        Set<String> registeredIds = new HashSet<>(state.podIds(scopeId));
        List<Map<String, String>> registered = new ArrayList<>();
        List<String> already = new ArrayList<>();
        List<Map<String, String>> pending = new ArrayList<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String name = entry.getKey();
            Map<String, String> info = state.podInfo(name);
            if (registeredIds.contains(name) && !info.isEmpty() && scopeId.equals(info.get("scope_id"))) {
                already.add(name);
                continue;
            }
            AdoptResult adopted = adoptOne(scopeId, name, entry.getValue(), contract);
            if (adopted.ok()) {
                Map<String, String> row = new LinkedHashMap<>();
                row.put("pod", name);
                row.put("pod_sse_url", adopted.sseUrl());
                registered.add(row);
            } else {
                Map<String, String> row = new LinkedHashMap<>();
                row.put("pod", name);
                row.put("reason", "probe_failed");
                pending.add(row);
            }
        }
        LOG.info("register_pods: scope={} declared={} registered={} already={} pending={}",
            scopeId, entries.size(), registered.size(), already.size(), pending.size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scope_id", scopeId);
        result.put("registered", registered);
        result.put("already_registered", already);
        result.put("pending", pending);
        return result;
    }

    /**
     * POST /api/session/deregister_pods: evict sessions and deregister (never deletes physically).
     *
     * <p>Deregistration is an explicit management action: active sessions on the Pod are evicted directly
     * (the gateway re-routes them); there is no force parameter and no POD_IN_USE rejection branch - the
     * response reports the eviction count.
     *
     * @param scopeId scope id
     * @param pods Pod names, may be {@code null}
     * @return {@code {deregistered, evicted_sessions}}
     * @throws InvalidParams outside routing mode or on invalid input
     */
    public Map<String, Object> deregisterPods(String scopeId, List<?> pods) {
        if (!ROUTING.equals(deployMode)) {
            throw new InvalidParams("deregister_pods is only available in routing deploy mode "
                + "(AGENT_RUNTIME_DEPLOY_MODE=routing)");
        }
        List<String> names = new ArrayList<>();
        for (Object raw : pods == null ? List.of() : pods) {
            String name = pyStrOrEmpty(raw).strip();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        if (scopeId == null || scopeId.isEmpty() || names.isEmpty()) {
            throw new InvalidParams("deregister_pods requires scope_id and non-empty pods");
        }
        List<String> evicted = new ArrayList<>();
        List<String> deregistered = new ArrayList<>();
        for (String name : names) {
            state.removeDeclared(scopeId, List.of(name));
            Map<String, String> info = state.podInfo(name);
            if (!info.isEmpty() && scopeId.equals(info.get("scope_id"))) {
                state.purge(name);
                if (smFacade != null) {
                    try {
                        Map<String, List<String>> result = smFacade.notifyPodDead(name);
                        evicted.addAll(result.getOrDefault("invalidated", List.of()));
                    } catch (RuntimeException exc) {
                        // Mirrors Python "except Exception": the 30s reconcile retries as a fallback
                        LOG.error("notify_pod_dead failed during deregister: pod={}", name, exc);
                    }
                }
            }
            deregistered.add(name);
        }
        LOG.info("deregister_pods: scope={} pods={} evicted_sessions={}",
            scopeId, PyCompat.repr(deregistered), evicted.size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deregistered", deregistered);
        result.put("evicted_sessions", evicted.size());
        return result;
    }

    /**
     * One adoption tick (called by reconcile): declared minus registered -> probe -> register.
     *
     * <p>StatefulSet same-name rebuild scenario: once the Pod is judged dead it is PURGEd (the declaration
     * stays); after the rebuild the host resolves to the new IP, the probe passes and this method registers it
     * again - no manual step. Returns (adopted, pending); a scope without a template raises InvalidParams (the
     * caller isolates per scope).
     *
     * @param scopeId scope id
     * @return {@code {adopted, pending}} (Python tuple)
     * @throws InvalidParams when the scope has no template
     */
    public int[] adoptDeclared(String scopeId) {
        ExternalContract contract = externalContract(scopeId);
        Set<String> registered = new HashSet<>(state.podIds(scopeId));
        int adopted = 0;
        int pending = 0;
        for (Map.Entry<String, String> entry : state.declaredEntries(scopeId).entrySet()) {
            String name = entry.getKey();
            if (registered.contains(name)) {
                continue;
            }
            String host;
            try {
                Object meta = JsonColumnCodec.loads(entry.getValue());
                Object rawHost = meta instanceof Map ? ((Map<?, ?>) meta).get("host") : null;
                host = PyCompat.truthy(rawHost) ? PyCompat.str(rawHost) : "";
            } catch (IllegalArgumentException exc) {
                LOG.warn("declared entry corrupt, skip: scope={} pod={}", scopeId, name);
                continue;
            }
            if (host.isEmpty()) {
                continue;
            }
            AdoptResult result = adoptOne(scopeId, name, host, contract);
            if (result.ok()) {
                adopted += 1;
            } else {
                pending += 1;
            }
        }
        return new int[] {adopted, pending};
    }

    // -------------------------------------------------------------- idempotency cache

    /**
     * Enumerates the scopes known to the RM (facade exit; used by the config_sync drain convergence).
     *
     * @return scope ids
     */
    public List<String> knownScopeIds() {
        return state.knownScopeIds();
    }

    private Optional<Map<String, String>> idemGet(String requestId) {
        String key = state.prefix() + "idem:" + requestId;
        String text = state.redis.opsForValue().get(key);
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        Object value;
        try {
            value = JsonColumnCodec.loads(text);
        } catch (IllegalArgumentException exc) {
            LOG.warn("idem cache corrupt, ignoring: request={} raw_prefix={}",
                requestId, PyCompat.repr(text.substring(0, Math.min(text.length(), IDEM_LOG_PREFIX))));
            return Optional.empty();
        }
        if (!(value instanceof Map) || ((Map<?, ?>) value).isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> cached = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
            cached.put(String.valueOf(entry.getKey()), PyCompat.str(entry.getValue()));
        }
        // Liveness check: the cached Pod may have been judged dead and PURGEd by watch/reclaim - replaying a
        // dead Pod would revive its registration on the SM side and keep feeding a dead address to retrying
        // clients. Then drop the cache and do a fresh acquire (overwritten on success).
        String podId = cached.getOrDefault("pod_id", "");
        if (!podId.isEmpty() && state.podInfo(podId).isEmpty()) {
            LOG.warn("acquire idem cache stale (pod purged), ignoring: request={} pod={}", requestId, podId);
            state.redis.delete(key);
            return Optional.empty();
        }
        // Renew on hit (repeated replays within the retry window)
        state.redis.expire(key, Duration.ofSeconds(Orchestrator.ACQUIRE_IDEM_TTL));
        return Optional.of(cached);
    }

    private void idemPut(String requestId, Map<String, String> result) {
        state.redis.opsForValue().set(state.prefix() + "idem:" + requestId, JsonColumnCodec.dumps(result),
            Duration.ofSeconds(Orchestrator.ACQUIRE_IDEM_TTL));
    }

    // -------------------------------------------------------------- helpers

    private long nowTs() {
        return clock.instant().getEpochSecond();
    }

    private static double monotonic() {
        return Orchestrator.monotonicNow();
    }

    private static String elapsedMs(long t0) {
        return String.format(Locale.ROOT, "%.1f", (System.nanoTime() - t0) / NANOS_PER_SECOND * MILLIS_PER_SECOND);
    }

    private static Map<String, String> podResult(String podId, String sseUrl) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("pod_id", podId);
        result.put("pod_sse_url", sseUrl);
        return result;
    }

    /** asyncio.sleep: an interrupt (task cancellation) restores the flag and propagates as cancellation. */
    private static void sleepSeconds(double seconds) {
        try {
            Thread.sleep(Math.round(seconds * MILLIS_PER_SECOND));
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            CancellationException cancelled = new CancellationException("interrupted while waiting");
            cancelled.initCause(exc);
            throw cancelled;
        }
    }

    /** Python {@code int(mapping.get(key, default))}. */
    private static int intOf(Map<String, ?> mapping, String key, int defaultValue) {
        if (mapping == null || !mapping.containsKey(key)) {
            return defaultValue;
        }
        return toPyInt(mapping.get(key));
    }

    /** Python {@code int(value)} (booleans count as 0/1). */
    private static int toPyInt(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        return PyCompat.pyIntConvert(value)
            .map(Number::intValue)
            .orElseThrow(() -> new IllegalArgumentException(
                "invalid literal for int(): " + PyCompat.repr(value)));
    }

    /** Python {@code str(value or "")}. */
    private static String pyStrOrEmpty(Object value) {
        return PyCompat.truthy(value) ? PyCompat.str(value) : "";
    }

    /**
     * Python {@code json.dumps({"host": host, "declared_ts": now}, ensure_ascii=False)}: default separators and
     * non-ASCII characters kept as they are, so the stored declaration is byte-identical to the Python service.
     */
    private static String declarationJson(String host, long declaredTs) {
        String quotedHost;
        try {
            quotedHost = PLAIN_JSON.writeValueAsString(host);
        } catch (JsonProcessingException exc) {
            throw new IllegalStateException("cannot serialise pod declaration host", exc);
        }
        return "{\"host\": " + quotedHost + ", \"declared_ts\": " + declaredTs + "}";
    }

    private static String firstNonEmpty(String first, String second) {
        return first != null && !first.isEmpty() ? first : second;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Object value) {
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return Map.of();
    }

    /**
     * Python {@code getattr(exc, name, "")}: the Pod client may attach the created Pod's id / namespace to the
     * deploy exception (DeployFailed contract), read here through a no-arg accessor ({@code name()} or
     * {@code getName()}) when the exception type has one.
     */
    private static String exceptionAttr(Throwable exc, String name) {
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (String accessor : List.of(name, getter)) {
            Method method;
            try {
                method = exc.getClass().getMethod(accessor);
            } catch (NoSuchMethodException absent) {
                continue;
            }
            try {
                Object value = method.invoke(exc);
                return value == null ? "" : String.valueOf(value);
            } catch (IllegalAccessException | InvocationTargetException failed) {
                LOG.debug("exception attribute unreadable: attr={}", accessor, failed);
                return "";
            }
        }
        return "";
    }

    /** Python {@code getattr(exc, "status", None)} for Kubernetes client errors. */
    private static int exceptionStatus(Throwable exc) {
        if (exc instanceof KubernetesClientException kce) {
            return kce.getCode();
        }
        String status = exceptionAttr(exc, "status");
        try {
            return status.isEmpty() ? -1 : Integer.parseInt(status.trim());
        } catch (NumberFormatException notNumeric) {
            return -1;
        }
    }
}
