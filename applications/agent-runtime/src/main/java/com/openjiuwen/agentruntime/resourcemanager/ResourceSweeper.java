/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/resource_manager/sweeper.py.
 *
 * <p>RM background jobs (RM design section 5.4): autoscale / reclaim / dead pod + health probe / orphan
 * reconcile.
 *
 * <p>Each job has one {@code *Once} method (with its own tick-level leader lock); scheduling is injected by main
 * through {@code SystemContext.create_single_leader_job}. Everything works per scope and never reads SM module
 * Redis keys (cross-module data only goes through the facade):
 * <ul>
 *   <li>autoscale (scenario H): idle &lt; min_idle_pods and max_pods not reached -&gt; placeholder deploy of a
 *       warm standby.</li>
 *   <li>reclaim (scenario K): two-level reclaim of the idle pool excess. Old version / old generation pods
 *       (ver/gen differs from the current config; acquire filters them out, so they have zero reuse value) are
 *       reclaimed <b>immediately without ageing</b>; current-version surplus (above the min_idle floor) is
 *       reclaimed after it has aged &ge; pod_ttl (absorbs reuse jitter). Both do K8s delete + PURGE +
 *       notify_pod_dead. Safety relies on the SM-side ZREM contract, SM state is not read.</li>
 *   <li>watch (scenarios J/N, 10 s): dead pod polling (dead phase enumeration) + AgentServer /health probing
 *       (2 consecutive failures = half dead) -&gt; clean up by dead pod.</li>
 *   <li>reconcile (scenario L, 30 s): Redis&lt;-&gt;K8s orphan reconcile + RM&lt;-&gt;SM stale pod reconcile
 *       (through the facade).</li>
 * </ul>
 *
 * <p>Business state lives in Redis; in-process state is limited to log de-duplication memories. Not a Spring
 * bean: main constructs it and registers the ticks as single-leader jobs.
 *
 * @since 2026-12-18
 */
public class ResourceSweeper {
    /** Consecutive probe failures that judge a pod half dead (guards against transient jitter, scenario N). */
    public static final int HEALTH_FAIL_THRESHOLD = 2;

    /*
     * Per-job tick upper bound (main.TICK_TIMEOUTS is built from these; never write them twice and let them
     * drift) and the tick-level execution lock TTL. **The lock TTL must be >= the tick upper bound** (2026-11
     * production incident: the autoscale/reclaim lock TTL was hard-coded to 2 s while real ticks ran 60~185 s,
     * so the lock expired early and another replica could enter the same tick concurrently; the reclaim side has
     * no lock_deploy backstop). The runner always releases at the end of each tick, so a long TTL only affects
     * the failure window "after the process is SIGKILLed the job stops for at most one TTL"; normal hand-over
     * is unaffected.
     */

    /** Heaviest path = deploy and wait for Ready (ready_timeout 300 s). */
    public static final int AUTOSCALE_TICK_TIMEOUT = 370;

    /** Reclaim tick upper bound in seconds. */
    public static final int RECLAIM_TICK_TIMEOUT = 60;

    /** Watch tick upper bound in seconds. */
    public static final int WATCH_TICK_TIMEOUT = 300;

    /** Reconcile tick upper bound in seconds. */
    public static final int RECONCILE_TICK_TIMEOUT = 300;

    /** Autoscale lock TTL. */
    public static final int AUTOSCALE_LOCK_TTL = AUTOSCALE_TICK_TIMEOUT + ResourceSweeper.LOCK_TTL_SLACK;

    /** Reclaim lock TTL. */
    public static final int RECLAIM_LOCK_TTL = RECLAIM_TICK_TIMEOUT + ResourceSweeper.LOCK_TTL_SLACK;

    /** Watch lock TTL. */
    public static final int WATCH_LOCK_TTL = WATCH_TICK_TIMEOUT + ResourceSweeper.LOCK_TTL_SLACK;

    /** Reconcile lock TTL. */
    public static final int RECONCILE_LOCK_TTL = RECONCILE_TICK_TIMEOUT + ResourceSweeper.LOCK_TTL_SLACK;

    /**
     * Capacity cap bonus while a drain epoch is active (hard-coded for now, graceful drain decision of
     * 2026-09-17; aligned with the +1 inside the two Lua gates of lua_scripts; change all three places
     * together).
     */
    public static final int DRAIN_SURGE_MARGIN = 1;

    /** Label selector constant export (cleanup default, referenced by tests). */
    static final String POD_LABEL_SELECTOR = Models.POD_LABEL_SELECTOR;

    /** Covers the "cancel this tick -> finally unlock" wind-down round trip. */
    private static final int LOCK_TTL_SLACK = 10;

    /** Deploy lock TTL used by the autoscale warm deploy. */
    private static final int AUTOSCALE_DEPLOY_LOCK_TTL = 360;

    /* Counter slots of one reconcile tick. */
    private static final int HEALED = 0;

    private static final int ORPHANS = 1;

    private static final int STALE = 2;

    private static final int FAILED = 3;

    private static final int FORGOTTEN = 4;

    private static final int VIEW = 5;

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime.resource_manager");

    /**
     * Parser with Python {@code json.loads} strictness: trailing content after the value (for example
     * {@code "{} x"}) is an error ("Extra data"), and the non-standard {@code NaN}/{@code Infinity} literals that
     * Python accepts are accepted too.
     */
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .build();

    private final ResourceState state;

    private final K8sPodClient k8s;

    private final SessionManagerFacade sm;

    private final ResourceOrchestrator orchestrator;

    private final int healthFailThreshold;

    private final BiConsumer<String, String> eventSink;

    private final String deployMode;

    private final Clock clock;

    /** Per-scope warning de-duplication of the routing-mode adopt phase (logging only). */
    private final Set<String> adoptScopeWarned = ConcurrentHashMap.newKeySet();

    /** Missing probe data warning de-duplication (logging only, never part of business decisions). */
    private final Set<String> probeGapWarned = ConcurrentHashMap.newKeySet();

    /*
     * Decision trace memories (logging only): per scope the previous tick's decision label / pending excess
     * signature. INFO only on change, so repeated steady-state decisions every second produce no noise.
     */
    private final Map<String, String> autoscaleState = new ConcurrentHashMap<>();

    private final Map<String, List<String>> reclaimState = new ConcurrentHashMap<>();

    /**
     * Creates a sweeper with the defaults of the Python constructor (own orchestrator, threshold
     * {@link #HEALTH_FAIL_THRESHOLD}, no event sink, deploy mode {@code full}, system UTC clock).
     *
     * @param rmState RM Redis state
     * @param k8s K8s pod client
     * @param smFacade in-process session manager facade (may be {@code null})
     */
    public ResourceSweeper(ResourceState rmState, K8sPodClient k8s, SessionManagerFacade smFacade) {
        this(rmState, k8s, smFacade, null, HEALTH_FAIL_THRESHOLD, null, "full", Clock.systemUTC());
    }

    /**
     * Creates a sweeper.
     *
     * @param rmState RM Redis state
     * @param k8s K8s pod client
     * @param smFacade in-process session manager facade ({@code SessionManagerFacade}); may be {@code null}
     * @param orchestrator orchestrator used for deploys and adoption; {@code null} builds a default one
     * @param healthFailThreshold consecutive probe failures that judge a pod half dead
     * @param eventSink evaluation event report {@code (scope_id, field)}; {@code null} disables reporting
     * @param deployMode {@code full} | {@code routing} (AGENT_RUNTIME_DEPLOY_MODE)
     * @param clock clock used for "now" in Unix seconds
     */
    public ResourceSweeper(ResourceState rmState, K8sPodClient k8s, SessionManagerFacade smFacade,
            ResourceOrchestrator orchestrator, int healthFailThreshold, BiConsumer<String, String> eventSink,
            String deployMode, Clock clock) {
        this.state = Objects.requireNonNull(rmState, "rmState");
        this.k8s = Objects.requireNonNull(k8s, "k8s");
        this.sm = smFacade;
        this.orchestrator = orchestrator != null ? orchestrator : new ResourceOrchestrator(rmState, k8s);
        this.healthFailThreshold = healthFailThreshold;
        this.eventSink = eventSink;
        this.deployMode = deployMode == null ? "full" : deployMode;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Reports a state transition event (scale up/down, dead judgement; low frequency, written directly).
     * Instrumentation must never hurt the business path.
     */
    private void emit(String scopeId, String field) {
        if (eventSink == null) {
            return;
        }
        try {
            eventSink.accept(scopeId, field);
        } catch (Exception e) { // mirrors Python except Exception: instrumentation never breaks the tick
            LOG.error("eval event sink failed: scope={} field={}", scopeId, field, e);
        }
    }

    // -------------------------------------------------------------- autoscale (H)

    /**
     * One autoscale tick (scenario H): top up warm standby pods of every known scope.
     */
    public void autoscaleOnce() {
        if ("routing".equals(deployMode)) {
            // routing mode: no create permission, so min_idle warm-up is impossible (external capacity = the
            // declared table; the customer scales the StatefulSet + register_pods). The job stays registered
            // (visible in the visualization) and the tick idles with a trace.
            LOG.debug("autoscale skipped (routing deploy mode)");
            return;
        }
        String token = newHex();
        if (!state.tryLock(state.k().lockAutoscale(), AUTOSCALE_LOCK_TTL, token)) {
            return;
        }
        long t0 = System.nanoTime();
        Map<String, Integer> outcomes = new TreeMap<>();
        try {
            for (String scopeId : state.knownScopeIds()) {
                // Per-scope isolation: a transient failure of one scope (Redis/internal error) does not abort the
                // whole tick, the other scopes are topped up as usual (otherwise scopes late in the iteration
                // order starve).
                String outcome;
                try {
                    outcome = autoscaleScope(scopeId);
                } catch (CancellationException cancelled) {
                    // Python CancelledError is a BaseException: "except Exception" never swallows it
                    throw cancelled;
                } catch (Exception e) { // mirrors Python except Exception: per-scope isolation, retry next tick
                    LOG.error("autoscale scope failed: scope={}", scopeId, e);
                    outcome = "scope_error";
                }
                outcomes.merge(outcome, 1, Integer::sum);
            }
        } finally {
            Orchestrator.runUninterruptibly(() -> state.unlock(state.k().lockAutoscale(), token));
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("autoscale tick: scopes={} {} duration_ms={}",
                    outcomes.values().stream().mapToInt(Integer::intValue).sum(),
                    outcomes.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                            .collect(Collectors.joining(" ")),
                    elapsedMs(t0));
        }
    }

    /** Top-up decision for one scope; returns the outcome label (aggregated into the tick summary log). */
    private String autoscaleScope(String scopeId) {
        String[] decided = autoscaleDecide(scopeId);
        String label = decided[0];
        String ctx = decided[1];
        // Decision trace: INFO only on change (including the first tick), so skip_warm <-> skip_max <-> deployed
        // flips can be replayed during troubleshooting while steady-state decisions produce no noise.
        String prev = autoscaleState.get(scopeId);
        if (!label.equals(prev)) {
            LOG.info("autoscale decision: scope={} {}\u2192{} {}",
                    scopeId, prev == null || prev.isEmpty() ? "-" : prev, label, ctx);
            autoscaleState.put(scopeId, label);
        }
        return label;
    }

    /** Body of the top-up decision; returns {outcome label, observed context k=v string}. */
    private String[] autoscaleDecide(String scopeId) {
        state.reapExpiredDeploying(scopeId); // self-heal placeholders left behind by crashes
        Map<String, String> cfg = state.loadScopeConfig(scopeId);
        int minIdle = Util.toInt(cfg.get("min_idle_pods"));
        int maxPods = Util.toInt(cfg.get("max_pods"), 1);
        if (minIdle <= 0) {
            return pair("skip_min_idle0", "min_idle=" + minIdle);
        }
        // The warm pool count **only counts the current version + generation**: after an A-class change the
        // idle pods of the old version, and after config_refresh those of the old generation, can never be
        // reused by acquire (want_ver + generation filter), so they must not satisfy min_idle - otherwise the
        // warm pool is pinned to the old version and every new traffic wave deploys cold (old version/old
        // generation pods are reclaimed by reclaim, which is version/generation aware).
        List<String> idle = state.idlePods(scopeId);
        List<String> warm = currentVersionIdle(scopeId, cfg, idle);
        if (warm.size() >= minIdle) {
            return pair("skip_warm",
                    "warm=" + warm.size() + " min_idle=" + minIdle + " idle_total=" + idle.size());
        }
        long total = (long) state.podCount(scopeId) + state.deployingCount(scopeId);
        // Drain epoch active -> capacity cap + SURGE_MARGIN: sunset old pods keep their slots until drain_until,
        // without headroom the new generation's top-up pod has nowhere to deploy (same bonus as the two Lua
        // gates).
        int cap = maxPods;
        if (state.drainUntil(scopeId).isPresent()) {
            cap += DRAIN_SURGE_MARGIN;
        }
        if (total >= cap) {
            return pair("skip_max",
                    "warm=" + warm.size() + " min_idle=" + minIdle + " total=" + total + " max_pods=" + maxPods
                            + (cap != maxPods ? " cap=" + cap + "(drain)" : ""));
        }
        // The warm deploy uses the cached pod_spec (the new value after a config_sync A-class change).
        // Shape probe: a missing main_container means an old flat cache from before the unified canonical form
        // (rendering would get an empty image) -> skip; it converges after the next config_sync/config_refresh
        // overwrite.
        Object parsed;
        try {
            parsed = parseJson(orDefault(cfg.get("pod_spec_json"), "{}"));
        } catch (JsonProcessingException e) {
            LOG.warn("autoscale: scope={} has invalid pod_spec_json, skip", scopeId);
            return pair("skip_bad_spec", "");
        }
        if (!truthy(parsed)) {
            return pair("skip_no_spec", "");
        }
        Map<String, Object> podSpec = asObject(parsed);
        if (!(podSpec.get("main_container") instanceof Map)) {
            LOG.warn("autoscale: scope={} pod_spec_json is legacy flat-form "
                    + "(no main_container), skip until re-pushed", scopeId);
            return pair("skip_legacy_spec", "");
        }
        String deployVer = cfg.get("deploy_ver");
        if (deployVer == null || deployVer.isEmpty()) {
            deployVer = Orchestrator.deployVer(podSpec);
        }
        String lockKey = state.k().lockDeploy(scopeId);
        String lockToken = "autoscale-" + newHex();
        String token = "warm-" + newHex();
        // Placeholder (counts against max_pods, does not touch the idle pool - topping up must not consume
        // existing warm pods) -> leader deploy -> REGISTER(idle_flag=True).
        String action = state.deployPlaceholder(scopeId, token);
        if (!"need_deploy".equals(action)) {
            state.clearDeployToken(scopeId, token);
            return pair("skip_" + action, "warm=" + warm.size() + " min_idle=" + minIdle);
        }
        if (!state.tryLock(lockKey, AUTOSCALE_DEPLOY_LOCK_TTL, lockToken)) {
            state.clearDeployToken(scopeId, token);
            return pair("skip_lock_busy", "warm=" + warm.size() + " min_idle=" + minIdle);
        }
        try {
            orchestrator.deployAndRegister(scopeId, podSpec, deployVer, token, true);
        } catch (CancellationException cancelled) {
            // Python CancelledError is a BaseException: "except Exception" never swallows it
            throw cancelled;
        } catch (Exception e) { // mirrors Python except Exception: sweeper self-heal path, log and go on
            LOG.error("autoscale deploy failed: scope={}", scopeId, e);
            emit(scopeId, "ev_autoscale_deploy_error");
            return pair("deploy_error", "warm=" + warm.size() + " min_idle=" + minIdle);
        } finally {
            Orchestrator.runUninterruptibly(() -> state.unlock(lockKey, lockToken));
        }
        emit(scopeId, "ev_autoscale_deployed");
        return pair("deployed",
                "warm=" + warm.size() + " min_idle=" + minIdle + " total=" + total + " max_pods=" + maxPods);
    }

    // -------------------------------------------------------------- reclaim (K)

    /**
     * Idle pods whose deploy_ver and generation both match the scope's current config (true warm standby).
     *
     * <p>When the config has no deploy_ver (legacy/hand-written) all pods count as current (conservative
     * compatibility); a generation missing on both sides (empty string) also counts as equal, so a scope that
     * was never refreshed sees zero behaviour change. After config_refresh old-generation idle pods are always
     * excess (reclaimed by reclaim) and the autoscale warm floor drops to zero (triggers a rebuild).
     */
    private List<String> currentVersionIdle(String scopeId, Map<String, String> cfg, List<String> idle) {
        String current = orDefault(cfg.get("deploy_ver"), "");
        if (current.isEmpty()) {
            return idle;
        }
        String generation = orDefault(cfg.get("generation"), "");
        List<String> warm = new ArrayList<>();
        for (String podId : idle) {
            Map<String, String> info = state.podInfo(podId);
            if (current.equals(info.get("deploy_ver"))
                    && orDefault(info.get("generation"), "").equals(generation)) {
                warm.add(podId);
            }
        }
        return warm;
    }

    /**
     * One reclaim tick (scenario K): version/generation aware two-level reclaim of the idle pool excess.
     */
    public void reclaimOnce() {
        String token = newHex();
        if (!state.tryLock(state.k().lockReclaim(), RECLAIM_LOCK_TTL, token)) {
            return;
        }
        long t0 = System.nanoTime();
        int scopes = 0;
        int reclaimed = 0;
        try {
            long now = nowTs();
            for (String scopeId : state.knownScopeIds()) {
                scopes += 1;
                try {
                    reclaimed += reclaimScope(scopeId, now);
                } catch (CancellationException cancelled) {
                    throw cancelled;
                } catch (Exception e) { // mirrors Python except Exception: per-scope isolation, retry next tick
                    LOG.error("reclaim scope failed: scope={}", scopeId, e);
                }
            }
        } finally {
            Orchestrator.runUninterruptibly(() -> state.unlock(state.k().lockReclaim(), token));
        }
        LOG.debug("reclaim tick: scopes={} reclaimed={} duration_ms={}", scopes, reclaimed, elapsedMs(t0));
    }

    /** Reclaim pass of one scope; returns the number of pods reclaimed. */
    private int reclaimScope(String scopeId, long now) {
        int reclaimed = 0;
        Map<String, String> cfg = state.loadScopeConfig(scopeId);
        int minIdle = Util.toInt(cfg.get("min_idle_pods"));
        long podTtl = Util.toInt(cfg.get("pod_ttl"), 300);
        List<String> idle = state.idlePods(scopeId);
        if ("routing".equals(deployMode)) {
            // External pods are not classified for reclaim: neither stale (version/generation do not apply) nor
            // excess (the declared table is the capacity; idle ageing does not apply and they do not take the
            // min_idle floor). Pods that lose their declaration (after scope deletion drop_declared) fall back to
            // the existing stale channel below and are drained.
            Set<String> declared = new HashSet<>(state.declaredNames(scopeId));
            idle = idle.stream().filter(p -> !declared.contains(p)).collect(Collectors.toList());
        }
        // Version + generation aware excess: the min_idle floor only protects idle pods of "the current version
        // and the current generation" (the earliest min_idle ones by idle-transition order); old version/old
        // generation idle pods can never be reused (acquire want_ver + generation filter) and are always
        // excess - otherwise after an A-class change or config_refresh the old warm pods are protected by the
        // floor forever, pinning the warm pool to the old version while squatting max_pods slots.
        List<String> warm = currentVersionIdle(scopeId, cfg, idle);
        Set<String> staleSet = new HashSet<>(idle);
        staleSet.removeAll(warm);
        List<String> stale = new ArrayList<>(new TreeSet<>(staleSet));
        if (stale.isEmpty() && idle.size() <= minIdle) {
            // Back to steady state: leave a convergence trace if the previous tick still had excess.
            List<String> prevSig = reclaimState.get(scopeId);
            if (prevSig != null && !prevSig.isEmpty()) {
                LOG.info("reclaim pending: scope={} excess=0", scopeId);
                reclaimState.put(scopeId, List.of());
            }
            return 0;
        }
        Map<String, Long> aged = new LinkedHashMap<>();
        for (String p : idle) {
            aged.put(p, state.idleSince(p));
        }
        List<String> rankedWarm = new ArrayList<>(warm);
        rankedWarm.sort(Comparator.comparingLong(p -> agedOf(aged, p)));
        List<String> overflow = sliceFrom(rankedWarm, minIdle);
        List<String> excess = new ArrayList<>(stale);
        excess.addAll(overflow);
        // Drain epoch (graceful drain, 2026-09-17): sunset pods (ver/gen behind, already softly removed from
        // the candidate set) are not reclaimed before drain_until - meanwhile bound sessions keep being served
        // on them (route affinity/touch only check pod:info, not the candidate set); the window is session_ttl
        // so active sessions end naturally. A missing key (expired/left over by an old version) falls back to
        // "reclaimable now"; the gate converges without breaking anything.
        Optional<Long> drain = state.drainUntil(scopeId);
        // Pending reclaim trace: INFO only when the excess membership changes (30 s tick, stable members are
        // not repeated); pods reclaimed on reaching age log through reclaimPod.
        List<String> sig = List.copyOf(excess);
        if (!sig.equals(reclaimState.get(scopeId))) {
            long maxAge = 0;
            boolean anyAge = false;
            for (String p : excess) {
                long a = agedOf(aged, p);
                if (a != 0) {
                    long age = now - a;
                    maxAge = anyAge ? Math.max(maxAge, age) : age;
                    anyAge = true;
                }
            }
            int due = 0;
            for (String p : stale) {
                if (drain.isEmpty() || now >= drain.get()) {
                    due += 1;
                }
            }
            for (String p : overflow) {
                long a = agedOf(aged, p);
                if (a != 0 && now - a >= podTtl) {
                    due += 1;
                }
            }
            String drainCtx = "";
            if (drain.isPresent() && excess.stream().anyMatch(staleSet::contains)) {
                drainCtx = " drain_wait=" + Math.max(0, drain.get() - now) + "s";
            }
            LOG.info("reclaim pending: scope={} excess={} pending={} oldest_age={}s pod_ttl={}s{} pods={}",
                    scopeId, excess.size(), excess.size() - due, anyAge ? maxAge : 0,
                    podTtl, drainCtx, String.join(",", excess));
            reclaimState.put(scopeId, sig);
        }
        // Two-level reclaim: stale pods (ver/gen behind) are reclaimed once the drain is due (a missing drain
        // falls back to immediately - acquire's want_ver + generation filter has already sentenced them, they
        // have zero reuse value and squatting only wastes max_pods slots and prolongs the config_sync/refresh
        // sunset gate wait); current-version surplus keeps the pod_ttl ageing to absorb "about to be reused"
        // jitter (real image cold start p50 ~ 12 s).
        int reclaimedStale = 0;
        for (String podId : excess) {
            boolean isStale = staleSet.contains(podId);
            long a = agedOf(aged, podId);
            if ((isStale && (drain.isEmpty() || now >= drain.get()))
                    || (!isStale && a != 0 && now - a >= podTtl)) {
                reclaimPod(podId, scopeId);
                reclaimed += 1;
                if (isStale) {
                    reclaimedStale += 1;
                }
            }
        }
        // Drain wind-down: stale pods were reclaimed in this tick and the registry has no lagging pod left ->
        // the epoch ends; DEL drain_until terminates the surge precisely (no surplus window left dangling on a
        // TTL). If lagging pods remain (including unreleased ones holding sessions) keep waiting.
        if (reclaimedStale > 0 && !state.hasLaggedPods(scopeId)) {
            state.clearDrainUntil(scopeId);
            LOG.info("sunset drain epoch done: scope={} (lagged pods all reclaimed, surge released)", scopeId);
        }
        return reclaimed;
    }

    private void reclaimPod(String podId, String scopeId) {
        LOG.info("reclaim idle pod: scope={} pod={}", scopeId, podId);
        purgeAndNotify(podId);
        emit(scopeId, "ev_reclaimed");
    }

    // -------------------------------------------------------------- watch (J/N)

    /**
     * Dead pod polling + health probing (same leader lock, 10 s tick).
     */
    public void watchOnce() {
        String token = newHex();
        if (!state.tryLock(state.k().lockWatch(), WATCH_LOCK_TTL, token)) {
            return;
        }
        long t0 = System.nanoTime();
        int pods = 0;
        int dead = 0;
        int failed = 0;
        try {
            for (String podId : state.allPodIds()) {
                pods += 1;
                // Per-pod isolation: a get_pod/info failure of one pod does not abort the whole tick -
                // all_pod_ids is in sorted deterministic order, so propagating would leave pods sorted later
                // without health probing forever (half-dead pod blind spot).
                try {
                    Map<String, String> info = state.podInfo(podId);
                    if (info.isEmpty()) {
                        continue;
                    }
                    if ("1".equals(info.get("external"))) {
                        // External pod (routing mode): zero K8s permission, skip the phase check; the HTTP health
                        // probe is the only liveness signal (intermediate states of a StatefulSet rebuild are
                        // naturally covered by the consecutive failure threshold of the probe).
                        healthProbe(podId, info);
                        continue;
                    }
                    Optional<PodInfo> pod = k8s.getPod(podId, info.getOrDefault("namespace", "default"));
                    if (pod.isEmpty() || Models.DEAD_POD_STATUSES.contains(pod.get().phase())) {
                        LOG.warn("dead pod detected: pod={} phase={} reason={}",
                                podId, pod.map(PodInfo::phase).orElse("NotFound"),
                                pod.map(PodInfo::reason).orElse(""));
                        dead += 1;
                        purgeAndNotify(podId);
                        emit(info.getOrDefault("scope_id", ""), "ev_pod_dead");
                        continue;
                    }
                    healthProbe(podId, info);
                } catch (CancellationException cancelled) {
                    throw cancelled;
                } catch (Exception e) { // mirrors Python except Exception: per-pod isolation, retry next tick
                    failed += 1;
                    LOG.error("watch probe failed: pod={}", podId, e);
                }
            }
        } finally {
            Orchestrator.runUninterruptibly(() -> state.unlock(state.k().lockWatch(), token));
        }
        LOG.debug("watch tick: pods={} dead={} failed={} duration_ms={}", pods, dead, failed, elapsedMs(t0));
    }

    /**
     * Scenario N: a pod that is Running/Ready in K8s but whose SSE hangs can only be found by this probe.
     *
     * <p>Probe parameters <b>prefer the ones baked into the pod itself</b> (stored in its info at REGISTER);
     * after an A-class change the scope's current config has moved on, and probing an old pod with the new
     * parameters would wrongly judge existing pods with active sessions half dead (breaking the sunset promise).
     * Old pods (info without these fields) fall back to the scope's current config.
     */
    private void healthProbe(String podId, Map<String, String> info) {
        String podIp = info.getOrDefault("pod_ip", "");
        if (podIp == null || podIp.isEmpty()) {
            warnProbeGap(podId, "pod_ip", info.getOrDefault("scope_id", ""));
            return;
        }
        // Pod-owned contract parameters -> fall back to the scope's current config (existing pods whose
        // pod:info has no sse_port/health_path).
        int ssePort = Util.toInt(info.get("sse_port"));
        if (ssePort == 0) {
            ssePort = scopeSsePort(info.getOrDefault("scope_id", ""));
        }
        if (ssePort == 0) {
            warnProbeGap(podId, "sse_port", info.getOrDefault("scope_id", ""));
            return;
        }
        String healthPath = info.get("health_path");
        if (healthPath == null || healthPath.isEmpty()) {
            healthPath = scopeHealthPath(info.getOrDefault("scope_id", ""));
        }
        probeGapWarned.remove(podId);
        if (k8s.probePodHealth(podId, info.getOrDefault("namespace", "default"), podIp, ssePort, healthPath)) {
            state.resetHealthFail(podId);
            return;
        }
        int fails = state.bumpHealthFail(podId);
        LOG.warn("health probe failed: pod={} ip={} consecutive={}", podId, podIp, fails);
        if (fails >= healthFailThreshold) {
            LOG.warn("half-dead pod judged dead: pod={} fails={}", podId, fails);
            purgeAndNotify(podId);
            emit(info.getOrDefault("scope_id", ""), "ev_pod_dead");
        }
    }

    /** Missing probe data (the probe is silently skipped): warn once per pod and missing field. */
    private void warnProbeGap(String podId, String missing, String scopeId) {
        String key = podId + ":" + missing;
        if (!probeGapWarned.add(key)) {
            return;
        }
        LOG.warn("health probe skipped (missing data): pod={} missing={} scope={} "
                        + "-- the SSE health probe of this pod was not executed",
                podId, missing, scopeId == null || scopeId.isEmpty() ? "-" : scopeId);
    }

    /** SSE port from the scope's current config; 0 when unknown (Python {@code None}). */
    private int scopeSsePort(String scopeId) {
        if (scopeId == null || scopeId.isEmpty()) {
            return 0;
        }
        Map<String, String> cfg = state.loadScopeConfig(scopeId);
        Object parsed;
        try {
            parsed = parseJson(orDefault(cfg.get("pod_spec_json"), "{}"));
        } catch (JsonProcessingException e) {
            return 0;
        }
        Map<String, Object> podSpec = asObject(parsed);
        // Unified canonical form: the name=sse item of the main container's ports; legacy flat cache -> None
        // (fall back).
        Object main = podSpec.get("main_container");
        if (main instanceof Map) {
            return Containers.mainSsePort(castMap(main));
        }
        return Util.toInt(podSpec.get("sse_port"));
    }

    /** Health probe path (same source as readiness: the main container probe path; default /health). */
    private String scopeHealthPath(String scopeId) {
        if (scopeId == null || scopeId.isEmpty()) {
            return "/health";
        }
        Map<String, String> cfg = state.loadScopeConfig(scopeId);
        Object parsed;
        try {
            parsed = parseJson(orDefault(cfg.get("pod_spec_json"), "{}"));
        } catch (JsonProcessingException e) {
            return "/health";
        }
        Map<String, Object> podSpec = asObject(parsed);
        Object main = podSpec.get("main_container");
        if (main instanceof Map) {
            return Containers.mainHealthPath(castMap(main));
        }
        Object path = podSpec.get("health_path");
        return truthy(path) ? String.valueOf(path) : "/health";
    }

    // -------------------------------------------------------------- reconcile (L)

    /**
     * One reconcile tick (scenario L): idle timer self-heal, retired scope sweep, routing-mode adoption,
     * Redis&lt;-&gt;K8s orphan reconcile and RM&lt;-&gt;SM stale pod reconcile.
     */
    public void reconcileOnce() {
        String token = newHex();
        if (!state.tryLock(state.k().lockReconcile(), RECONCILE_LOCK_TTL, token)) {
            return;
        }
        long t0 = System.nanoTime();
        int[] c = new int[VIEW + 1]; // healed, orphans, stale, failed, forgotten, view size
        try {
            reconcileBody(c);
        } finally {
            Orchestrator.runUninterruptibly(() -> state.unlock(state.k().lockReconcile(), token));
            LOG.debug("reconcile tick: pods={} healed={} orphans={} stale={} forgotten={} failed={} "
                    + "duration_ms={}", c[5], c[0], c[1], c[2], c[4], c[3], elapsedMs(t0));
        }
    }

    private void reconcileBody(int[] c) {
        // 0. Idle timer self-heal (the only crash window of the no-Lua mode, shorter than one reconcile period):
        //    the process dies after release's EXEC(SADD idle) succeeded but before SET idle_since -> the idle
        //    member has no timer, reclaim's aged=0 is always falsy and never reaches age (the slot is squatted
        //    forever). Re-start the timer with SET NX; harmless for the Lua mode (the window does not exist, NX
        //    is always a no-op).
        for (String scopeId : state.knownScopeIds()) {
            try {
                long now0 = nowTs();
                for (String podId : state.idlePods(scopeId)) {
                    try {
                        if (state.idleSince(podId) != 0) {
                            continue;
                        }
                        if (state.podInfo(podId).isEmpty()) {
                            continue; // info already cleared: do not resurrect PURGEd bookkeeping
                        }
                        if (state.setIdleSinceIfAbsent(podId, now0)) {
                            c[HEALED] += 1;
                            LOG.warn("reconcile healed missing idle_since: pod={} scope={}", podId, scopeId);
                        }
                    } catch (Exception e) { // mirrors Python except Exception: per-pod isolation
                        c[FAILED] += 1;
                        LOG.error("reconcile idle_since heal failed: pod={}", podId, e);
                    }
                }
            } catch (Exception e) { // mirrors Python except Exception: per-scope isolation
                c[FAILED] += 1;
                LOG.error("reconcile idle heal scope failed: scope={}", scopeId, e);
            }
        }

        // 0.2 Empty-shell scope reclaim (2026-11): scopes already retired (config_sync diffusion step 3 pushed
        //     retired=1) and fully drained -> delete config + leave the index. The config key used to have no
        //     TTL and no delete point at all, so pool parameters of deleted scopes stayed forever: every
        //     config_sync re-pushed min_idle=0 for them and autoscale/reclaim iterated them every tick (5 of 6
        //     scopes in production were such zombies). The criterion only trusts the retired flag + a complete
        //     empty shell, see state.forget_scope.
        c[FORGOTTEN] += sweepRetiredScopes();

        // 0.5 External adoption (routing mode): declared minus registered -> HTTP probe -> register.
        //     Automatic recovery path of a same-name StatefulSet rebuild (the declaration survives the dead
        //     judgement PURGE; once the rebuild finishes the host resolves to the new IP and the pod returns to
        //     the pool when the probe passes); the 30 s tick is the lower bound of the recovery window (dead
        //     judgement 10 s + rebuild + this tick + service start, a little over a minute).
        if ("routing".equals(deployMode)) {
            for (String scopeId : state.declaredScopeIds()) {
                try {
                    if (!state.hasScopeConfig(scopeId)) {
                        // config key missing (FLUSHDB/extreme state): leave the declaration alone (deleting a
                        // customer declaration by mistake is irreversible), warn once and wait for config_sync.
                        if (adoptScopeWarned.add(scopeId)) {
                            LOG.warn("adopt skipped, scope config missing: scope={}", scopeId);
                        }
                        continue;
                    }
                    int[] result = orchestrator.adoptDeclared(scopeId);
                    int adopted = result[0];
                    int pending = result[1];
                    if (adopted != 0 || pending != 0) {
                        LOG.info("adopt tick: scope={} adopted={} pending={}", scopeId, adopted, pending);
                    }
                } catch (Exception e) { // mirrors Python except Exception: per-scope isolation, retry next tick
                    c[FAILED] += 1;
                    LOG.error("adopt scope failed: scope={}", scopeId, e);
                }
            }
        }

        // 1. Redis<->K8s: pods recorded in Redis but gone from K8s -> clean up (watch backstop).
        for (String podId : state.allPodIds()) {
            // Per-pod isolation (same as watch_once: sorted deterministic order, a single failure must not
            // starve the rest).
            try {
                Map<String, String> info = state.podInfo(podId);
                if (info.isEmpty()) {
                    continue;
                }
                if ("1".equals(info.get("external"))) {
                    // External pods have zero K8s permission: there is no get-based reconcile; the liveness
                    // criterion is entirely watch's HTTP probe, and after purge the adopt loop re-adopts them.
                    continue;
                }
                Optional<PodInfo> pod = k8s.getPod(podId, info.getOrDefault("namespace", "default"));
                if (pod.isEmpty()) {
                    LOG.warn("orphan pod (absent in k8s): pod={}", podId);
                    c[ORPHANS] += 1;
                    purgeAndNotify(podId);
                    emit(info.getOrDefault("scope_id", ""), "ev_pod_dead");
                }
            } catch (Exception e) { // mirrors Python except Exception: per-pod isolation, retry next tick
                c[FAILED] += 1;
                LOG.error("reconcile orphan check failed: pod={}", podId, e);
            }
        }

        // 2. RM<->SM: pods held by RM that SM no longer routes to (stale) -> move to idle (reclaimed by pod_ttl).
        List<Map<String, String>> view = new ArrayList<>();
        for (String podId : state.allPodIds()) {
            String scopeId;
            try {
                scopeId = state.podScope(podId);
            } catch (Exception e) { // mirrors Python except Exception: per-pod isolation
                c[FAILED] += 1;
                LOG.error("reconcile pod_scope failed: pod={}", podId, e);
                continue;
            }
            if (scopeId != null && !scopeId.isEmpty()) {
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("pod_id", podId);
                entry.put("scope_id", scopeId);
                view.add(entry);
                c[VIEW] = view.size();
            }
        }
        if (view.isEmpty() || sm == null) {
            return;
        }
        Map<String, List<Map<String, String>>> result;
        try {
            result = sm.reconcilePods(view);
        } catch (Exception e) { // mirrors Python except Exception: facade failed as a whole, skip this tick
            LOG.error("reconcile_pods (sm facade) failed, skip this tick", e);
            return;
        }
        long now = nowTs();
        Collection<Map<String, String>> staleEntries =
                result == null ? List.of() : result.getOrDefault("stale", List.of());
        for (Map<String, String> entry : staleEntries) {
            try {
                state.release(requireKey(entry, "pod_id"), requireKey(entry, "scope_id"), now);
                c[STALE] += 1;
                LOG.info("reconcile stale pod \u2192 idle: pod={} scope={}",
                        entry.get("pod_id"), entry.get("scope_id"));
            } catch (Exception e) { // mirrors Python except Exception: per-pod isolation
                c[FAILED] += 1;
                LOG.error("reconcile stale release failed: pod={}", entry.get("pod_id"), e);
            }
        }
    }

    /**
     * Retired and empty-shell scopes -&gt; forget (returns the number forgotten; per-scope isolation).
     *
     * <p>The empty-shell criterion needs all four: candidate set / placeholders / idle pool / external declared
     * table all empty. Any remaining pod trace keeps the scope (existing sessions are still served on it; it is
     * collected on a later tick after draining).
     */
    private int sweepRetiredScopes() {
        int forgotten = 0;
        for (String scopeId : state.knownScopeIds()) {
            try {
                Map<String, String> cfg = state.loadScopeConfig(scopeId);
                if (!"1".equals(cfg.get("retired"))) {
                    continue;
                }
                if (state.podCount(scopeId) != 0) {
                    continue;
                }
                if (state.deployingCount(scopeId) != 0) {
                    continue;
                }
                if (!state.idlePods(scopeId).isEmpty()) {
                    continue;
                }
                if (!state.declaredNames(scopeId).isEmpty()) {
                    continue;
                }
                state.forgetScope(scopeId);
                forgotten += 1;
                LOG.info("retired scope forgotten: scope={} (no pods/deploying/"
                        + "idle/declared left; config_sync will no longer re-push it)", scopeId);
            } catch (Exception e) { // mirrors Python except Exception: per-scope isolation, retry next tick
                LOG.error("retired scope sweep failed: scope={}", scopeId, e);
            }
        }
        return forgotten;
    }

    // -------------------------------------------------------------- cleanup

    /**
     * Three-step cleanup: K8s delete (if still present) -&gt; LUA_PURGE -&gt; notify_pod_dead (triggers scenario
     * G).
     *
     * <p>Idempotent: PURGE / delete(NotFound) / notify are all idempotent. <b>When delete fails with a non-404
     * the whole cleanup is abandoned for this tick</b> (the record stays in pods:all, watch/reconcile retry on
     * the next tick) - continuing with PURGE would detach the still living physical pod from the Redis
     * enumeration source, and reconcile only goes Redis -&gt; K8s, so no task would ever retry deleting it
     * (unbounded orphan accumulation).
     *
     * <p>External pods (info.external=1, routing mode) skip the K8s delete - their physical lifecycle belongs to
     * the customer StatefulSet and the SA has no delete permission (a 403 would trigger the "abandon this tick"
     * above and block deregistration forever); PURGE + notify directly, and after a same-name StatefulSet
     * rebuild the adopt loop re-adopts them.
     */
    void purgeAndNotify(String podId) {
        Map<String, String> info = state.podInfo(podId);
        if (!info.isEmpty() && !"1".equals(info.get("external"))) {
            try {
                k8s.delete(podId, info.getOrDefault("namespace", "default"));
            } catch (Exception e) { // mirrors Python except Exception: abandon this tick, retry next (see Javadoc)
                LOG.error("k8s delete failed during purge, skip this tick: pod={}", podId, e);
                return;
            }
        }
        String scopeId;
        try {
            scopeId = state.purge(podId);
        } catch (Exception e) { // mirrors Python except Exception: PURGE failed, watch/reconcile retry next tick
            LOG.error("redis purge failed: pod={}", podId, e);
            return;
        }
        LOG.info("pod purged: pod={} scope={}", podId, scopeId == null || scopeId.isEmpty() ? "-" : scopeId);
        if (sm != null) {
            try {
                sm.notifyPodDead(podId);
            } catch (Exception e) { // mirrors Python except Exception: the 30 s reconcile retries it
                LOG.error("notify_pod_dead failed: pod={}", podId, e);
            }
        }
    }

    // -------------------------------------------------------------- helpers

    private long nowTs() {
        return clock.instant().getEpochSecond();
    }

    private static String newHex() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static long elapsedMs(long t0) {
        return Math.round((System.nanoTime() - t0) / 1_000_000.0);
    }

    private static String[] pair(String label, String ctx) {
        return new String[] {label, ctx};
    }

    private static String orDefault(String value, String dflt) {
        return value == null || value.isEmpty() ? dflt : value;
    }

    private static long agedOf(Map<String, Long> aged, String podId) {
        Long value = aged.get(podId);
        return value == null ? 0L : value;
    }

    private static String requireKey(Map<String, String> entry, String key) {
        String value = entry.get(key);
        if (value == null && !entry.containsKey(key)) {
            throw new IllegalStateException("missing key in reconcile entry: " + key);
        }
        return value;
    }

    /** Python slice {@code list[start:]} (negative start counts from the end). */
    private static <T> List<T> sliceFrom(List<T> list, int start) {
        int n = list.size();
        int from = start < 0 ? Math.max(0, n + start) : Math.min(start, n);
        return new ArrayList<>(list.subList(from, n));
    }

    /**
     * Python {@code json.loads}: one JSON value, nothing but whitespace after it.
     *
     * @param raw JSON text
     * @return parsed value ({@code Map}, {@code List}, scalar or {@code null})
     * @throws JsonProcessingException on malformed input or trailing tokens (Python {@code ValueError})
     */
    static Object parseJson(String raw) throws JsonProcessingException {
        return JSON.readValue(raw, Object.class);
    }

    /** Python {@code dict} access on the parsed spec; a non-object value fails like Python's AttributeError. */
    private static Map<String, Object> asObject(Object parsed) {
        if (parsed instanceof Map) {
            return castMap(parsed);
        }
        throw new IllegalStateException("pod_spec_json is not a JSON object: "
                + (parsed == null ? "null" : parsed.getClass().getSimpleName()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    /** Python truthiness for JSON values. */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value instanceof Collection<?> col) {
            return !col.isEmpty();
        }
        return true;
    }
}
