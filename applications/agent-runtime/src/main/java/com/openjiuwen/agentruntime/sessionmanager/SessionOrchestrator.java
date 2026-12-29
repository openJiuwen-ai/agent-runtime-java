/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.AgentRuntimeConfig;
import com.openjiuwen.agentruntime.AgentRuntimeError;
import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.agentruntime.Errors;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.MaxPodsReached;
import com.openjiuwen.agentruntime.NoPodAvailable;
import com.openjiuwen.agentruntime.PodsStartingUp;
import com.openjiuwen.agentruntime.ScopeFull;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.evaluation.ScopeTelemetryBuffer;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Port of agent_runtime/session_manager/orchestrator.py (SessionOrchestrator).
 *
 * <p>Session Manager route/touch orchestration (SM design sections 5.2 / 5.3).
 *
 * <p>Route main loop: idempotent replay (handler layer), then resolve plus affinity-hold decision, then
 * atomic arbitration by LUA_ROUTE_PLACE:
 * <ul>
 *   <li>refresh/placed: read the pod sse_url and return it to the gateway (direct data plane, SM is
 *       bypassed);</li>
 *   <li>rebind: the binding was lazily reclaimed (expired / pod registration gone), retry with the
 *       first-fit result;</li>
 *   <li>scope_full: scenario F fast-fail - immediately 503 SCOPE_FULL with retry_after, no queueing and
 *       no subscription (the bounded wait was removed entirely in 2026-09 because the redis-py asyncio
 *       RedisCluster has no pubsub implementation; back pressure is the gateway's exponential
 *       back-off);</li>
 *   <li>need_acquire: call {@code rm_facade.acquire} to scale out by one pod, register it in the
 *       candidate set with register_pod and run again.</li>
 * </ul>
 *
 * <p><b>Scope affinity hold</b> (2026-09-scope-affinity-hold, #152): a session that already has a
 * binding keeps its bound scope instead of migrating immediately under recomputed rules; re-ordering
 * never disturbs it, and disabled / revoked scopes are reclaimed within the RM drain window.
 *
 * <p><b>Total budget of one route call</b>: one round of the need_acquire branch may trigger a full
 * deploy (ready_timeout defaults to 300 s). Without a total budget a single request could block for
 * max_pods x ready_timeout while pods keep scaling out, so the main loop checks a <b>derived total
 * budget</b> ({@code template.ready_timeout + margin}) on every iteration and answers 503 once it is
 * exceeded (coarsened to NoPodAvailable, the real cause is logged at WARNING). Cold-start
 * compatibility: after the budget is exceeded the RM acquire still completes in the background and
 * lands in the idem cache (TTL 60 s), so a gateway retry with the same request_id replays the result.
 *
 * <p>No in-process state; all state lives in Redis.
 *
 * @since 2026-12-18
 */
@Service
public class SessionOrchestrator {
    private static final Logger LOG = LoggerFactory.getLogger(SessionOrchestrator.class);

    private static final String DEPLOY_MODE_ROUTING = "routing";

    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final SessionState state;

    private final ConfigStore config;

    private final ResourceManagerFacade rm;

    private final int defaultSessionTtl;

    private final ScopeTelemetryBuffer telemetry;

    private final String deployMode;

    private final Clock clock;

    /**
     * Total budget margin in seconds; Python reads the module constant {@code ROUTE_BUDGET_MARGIN_SEC} at call
     * time, so tests may patch it (package-private for the same purpose).
     */
    double routeBudgetMarginSec = Orchestrator.ROUTE_BUDGET_MARGIN_SEC;

    /**
     * Spring constructor: settings come from {@link AgentRuntimeConfig} ({@code default_session_ttl},
     * {@code deploy_mode}), the telemetry buffer is optional (Python {@code telemetry=None}).
     *
     * @param smState session manager Redis state
     * @param configStore routing configuration store
     * @param rmFacade in-process resource manager facade
     * @param arc agent runtime configuration
     * @param telemetry per-scope evaluation counters, may be absent
     * @param clock wall clock for {@code now_ts()}
     */
    @Autowired
    public SessionOrchestrator(
        SessionState smState,
        ConfigStore configStore,
        ResourceManagerFacade rmFacade,
        AgentRuntimeConfig arc,
        ObjectProvider<ScopeTelemetryBuffer> telemetry,
        Clock clock) {
        this(smState, configStore, rmFacade,
            new Options(arc.defaultSessionTtl(), telemetry.getIfAvailable(), arc.deployMode()), clock);
    }

    /**
     * Explicit constructor (Python keyword arguments {@code default_session_ttl}, {@code telemetry},
     * {@code deploy_mode}).
     *
     * @param smState session manager Redis state
     * @param configStore routing configuration store
     * @param rmFacade in-process resource manager facade
     * @param options keyword options
     * @param clock wall clock for {@code now_ts()}
     */
    public SessionOrchestrator(
        SessionState smState,
        ConfigStore configStore,
        ResourceManagerFacade rmFacade,
        Options options,
        Clock clock) {
        this.state = smState;
        this.config = configStore;
        this.rm = rmFacade;
        this.defaultSessionTtl = options.defaultSessionTtl();
        this.telemetry = options.telemetry();
        this.deployMode = options.deployMode() == null ? "full" : options.deployMode();
        this.clock = clock;
    }

    /**
     * Keyword options of the Python constructor.
     *
     * @param defaultSessionTtl default session TTL in seconds (Python default 60)
     * @param telemetry scope telemetry buffer, {@code null} for none
     * @param deployMode {@code full} or {@code routing} ({@code AGENT_RUNTIME_DEPLOY_MODE})
     * @since 2026-12-18
     */
    public record Options(int defaultSessionTtl, ScopeTelemetryBuffer telemetry, String deployMode) {
        /**
         * Python defaults: TTL 60, no telemetry, {@code full} mode.
         *
         * @return the default options
         */
        public static Options defaults() {
            return new Options(60, null, "full");
        }
    }

    // -------------------------------------------------------------- route

    /**
     * Synchronous routing plus quota reservation (critical path).
     *
     * @param requestId request id (idempotency key)
     * @param sessionId session id
     * @param groupId group id
     * @param botId bot id
     * @param userId user id
     * @return mutable map {@code {pod_sse_url, pod_id}}
     * @throws AgentRuntimeError InvalidParams / ConfigNotFound / ScopeFull / NoPodAvailable
     */
    public Map<String, Object> route(
        String requestId, String sessionId, String groupId, String botId, String userId) {
        if (isEmpty(sessionId) || isEmpty(groupId) || isEmpty(botId) || isEmpty(userId)) {
            throw new InvalidParams(
                "route requires session_id/group_id/bot_id/user_id, got "
                    + "session_id=" + pyRepr(sessionId) + " group_id=" + pyRepr(groupId) + " "
                    + "bot_id=" + pyRepr(botId) + " user_id=" + pyRepr(userId));
        }
        if (Util.keyUnsafe(sessionId)) {
            // session_id goes into key names (session:{sid}): '{' or '}' would break hash tag slot affinity
            throw new InvalidParams("session_id must not contain '{' or '}': " + pyRepr(sessionId));
        }
        // Route matching: first-fit over (index, scope_id) on the snapshot
        var resolved = config.resolve(userId, groupId, botId);
        final String scopeId = resolved.getKey();
        final Template template = resolved.getValue();
        // Scope affinity hold (2026-09-scope-affinity-hold, #152): an existing binding keeps its bound
        // scope (pod liveness is decided atomically inside Lua) instead of migrating existing sessions
        // under the per-request first-fit - re-prioritisation never disturbs old sessions. Disable /
        // revoke / scope deletion triggers a gen bump from config_sync and a bounded reclaim within the
        // RM drain window; once the pod is gone ROUTE_PLACE returns rebind and only then is the session
        // placed under the new rules. First-fit only decides where new (and rebound) sessions go. The
        // refresh branch only consumes expiry/session_ttl, the gate parameters never reach it.
        Map<String, ?> binding = state.sessionHash(sessionId);
        String targetScope = scopeId;
        int sttl = template.sessionTtl();
        if (binding != null && !str(binding.get("scope_id")).isEmpty() && !str(binding.get("pod_id")).isEmpty()) {
            targetScope = str(binding.get("scope_id"));
            if (!targetScope.equals(scopeId)) {
                var scoped = config.scopeTemplate(targetScope);
                Template btpl = scoped.getValue();
                if (btpl != null) {
                    sttl = btpl.sessionTtl();
                } else {
                    // scope/template vanished from the snapshot: fall back to the session_ttl kept in the
                    // binding hash
                    String stored = str(binding.get("session_ttl")).strip();
                    if (isAsciiDigits(stored) && parsePositive(stored) > 0) {
                        sttl = parsePositive(stored);
                    }
                }
            }
        }
        // total_deadline (total budget): scale-out plus re-arbitration chain = ready_timeout + margin.
        // It caps the unbounded need_acquire loop (one round may trigger a full deploy), not the cold
        // start itself; after a budget 503 the RM acquire still completes and lands in the idem cache,
        // so a retry with the same request_id replays it (see class Javadoc).
        final double margin = routeBudgetMarginSec;
        final double totalBudget = template.readyTimeout() + margin;
        final long t0 = System.nanoTime();
        final long totalDeadline = t0 + (long) (totalBudget * NANOS_PER_SECOND);

        // Per-scope evaluation counters (scope is known after resolve; pure memory, never hurts business)
        boolean routeOk = false;
        String routeCode = null;
        int acquireRound = 0;
        // routing: pod_ids this request already asked RM for and tried. Peer reuse may keep handing back
        // the same full machine - only "got the same already-tried pod again" fails fast; a different
        // machine or a freshly warmed new pod_id may still acquire again (finer than acquire_round>=1).
        Set<String> triedPods = new LinkedHashSet<>();
        try {
            while (true) {
                // Total budget: one need_acquire round may trigger a full deploy (ready_timeout scale);
                // without it a single request could block max_pods x ready_timeout while pods scale out.
                if (System.nanoTime() - totalDeadline >= 0) {
                    // Coarsened externally to NO_POD_AVAILABLE (acquire-side convention, real cause logged
                    // before mapping) - the budget is only exhausted on the need_acquire path, i.e. "no
                    // pod could be scaled out within the budget".
                    LOG.warn("route: total budget exhausted: scope={} request_id={} budget={}s "
                            + "(ready_timeout={}s + margin {}s)",
                        scopeId, requestId, fmt0(totalBudget), template.readyTimeout(),
                        fmt0(margin));
                    throw new NoPodAvailable(
                        "scope " + scopeId + " route budget exhausted (" + fmt0(totalBudget)
                            + "s = ready_timeout " + template.readyTimeout() + "s + margin, acquire included)",
                        Errors.DEFAULT_RETRY_AFTER);
                }
                long now = nowTs();
                SessionState.RoutePlaceResult placed = state.routePlace(
                    sessionId,
                    targetScope,
                    now + sttl,
                    sttl,
                    template.scopeConcurrency(),
                    template.podConcurrency(),
                    // routing mode bypasses the derived max_pods "full" check (see ROUTING_MAX_PODS_SENTINEL);
                    // full mode is unchanged
                    DEPLOY_MODE_ROUTING.equals(deployMode)
                        ? Orchestrator.ROUTING_MAX_PODS_SENTINEL : template.maxPods(),
                    now);
                String action = placed.action();
                String podId = placed.podId();

                if ("rebind".equals(action)) {
                    // Binding lazily reclaimed (expired / pod registration gone): retry with first-fit.
                    // A call that saw a binding never places in that call (prevents redeploying into a
                    // disabled / deleted scope)
                    if (!targetScope.equals(scopeId)) {
                        targetScope = scopeId;
                        sttl = template.sessionTtl();
                    }
                    continue;
                }

                if ("refresh".equals(action) || "placed".equals(action)) {
                    String sseUrl = state.podSseUrl(targetScope, podId);
                    if (isEmpty(sseUrl)) {
                        // Extreme race: the pod was just cleaned by notify_pod_dead. The refresh branch of
                        // ROUTE_PLACE has an info liveness guard, so the next round lazily reclaims the dead
                        // binding and places again (continue is not a spin)
                        LOG.warn("route: pod info missing, retrying: scope={} pod={} session={} action={}",
                            targetScope, podId, sessionId, action);
                        continue;
                    }
                    if (LOG.isInfoEnabled()) {
                        LOG.info("route: session={} scope={} pod={} action={} request_id={} duration_ms={}",
                            sessionId, targetScope, podId, action, requestId, fmtMillis(t0));
                    }
                    routeOk = true;
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("pod_sse_url", sseUrl);
                    result.put("pod_id", podId);
                    return result;
                }

                if ("scope_full".equals(action)) {
                    // Scenario F fast-fail: the Lua gate is the only arbiter, rejected callers return within
                    // milliseconds. DEBUG is enough - the metrics middleware already logs an INFO summary
                    // with error_code=SCOPE_FULL per request; INFO here would double the noise in storms
                    LOG.debug("route: scope full, fast-fail: scope={} request={} scope_concurrency={}",
                        targetScope, requestId, template.scopeConcurrency());
                    throw new ScopeFull(
                        "scope " + targetScope + " at concurrency limit (" + template.scopeConcurrency() + ")",
                        Errors.DEFAULT_RETRY_AFTER);
                }

                // action == "need_acquire": all existing pods full and max_pods not reached, RM scales +1
                if (!targetScope.equals(scopeId)) {
                    // Defensive: the hold state should not get here (only the gap of a concurrent DEL of
                    // the hash) - reset first, then scale out, so the resolved template's pod_spec is never
                    // pushed into the RM configuration of the held scope
                    targetScope = scopeId;
                    sttl = template.sessionTtl();
                }
                if (telemetry != null) {
                    telemetry.observeAcquire(targetScope, "need_acquire");
                }
                // acquire is not a session-slot reservation. Another route may fill the returned pod
                // before our next placement. Reusing its idem key here would replay that full pod forever.
                // Give each completed allocation its own deterministic key, so retries of the same route
                // still replay rather than duplicate deploys.
                String acquireId = acquireRound == 0 || isEmpty(requestId)
                    ? requestId : requestId + ":acquire:" + acquireRound;
                String[] acquired = acquirePod(targetScope, template, acquireId);
                podId = acquired[0];
                String sseUrl = acquired[1];
                // routing: RM does not read the SM gates, peer reuse may hand back a full machine.
                // The same pod_id handed back again means truly exhausted (prevents idling on one
                // machine); a new pod_id passes.
                if (DEPLOY_MODE_ROUTING.equals(deployMode) && triedPods.contains(podId)) {
                    if (LOG.isWarnEnabled()) {
                        LOG.warn("route: routing re-acquired tried pod → exhausted: scope={} request={} pod={} "
                                + "tried={}",
                            targetScope, requestId, podId, pyReprList(triedPods));
                    }
                    throw new NoPodAvailable(routingExhaustedMessage(targetScope), Errors.DEFAULT_RETRY_AFTER);
                }
                if (DEPLOY_MODE_ROUTING.equals(deployMode)) {
                    triedPods.add(podId);
                }
                acquireRound += 1;
                state.registerPod(targetScope, podId, sseUrl, template.deployVer());
                // Run ROUTE_PLACE again: Lua atomically competes for free slots, acquire is not assumed to
                // have reserved capacity.
            }
        } catch (AgentRuntimeError exc) {
            routeCode = exc.code();
            throw exc;
        } finally {
            if (telemetry != null) {
                telemetry.observeRoute(targetScope, routeOk, routeCode);
            }
        }
    }

    // -------------------------------------------------------------- internal

    /**
     * Calls RM to scale out by one pod; RM failures are mapped to the external NO_POD_AVAILABLE (503).
     *
     * @return {@code [pod_id, pod_sse_url]}
     */
    private String[] acquirePod(String scopeId, Template template, String requestId) {
        final long t0 = System.nanoTime();
        Map<String, ?> acquired;
        try {
            acquired = rm.acquire(scopeId, template.deploySubset(), template.poolConfig(), requestId);
        } catch (PodsStartingUp exc) {
            // Cold start in progress: a deploy is in flight and the follower waiting room is full / timed
            // out - a new pod comes soon, this is not the max_pods cap. The client-visible text uses cold
            // start wording; the real cause goes to the mapped_from log (2026-09-21 wmq record: with pc=1
            // this was mislabelled "reached max_pods=400" while the total was far below the cap).
            LOG.warn("acquire mapped to NO_POD_AVAILABLE: scope={} mapped_from={} request_id={} detail={}",
                scopeId, exc.code(), requestId, exc.message());
            throw new NoPodAvailable(
                "scope " + scopeId + " Pod 冷启动中，暂时没有可用 Pod，请稍后再试", Errors.DEFAULT_RETRY_AFTER, exc);
        } catch (MaxPodsReached exc) {
            // max_pods reached: total capacity is already >= the scope budget, only quota release helps.
            // The external error code is coarsened to NO_POD_AVAILABLE - the real cause is logged before
            // mapping and stays invisible to the client. Routing mode uses external-supply wording
            // (capacity at the top needs the StatefulSet scaled and new addresses registered, not "wait
            // for a deploy" - the difference matters for the caller's troubleshooting).
            LOG.warn("acquire mapped to NO_POD_AVAILABLE: scope={} mapped_from={} request_id={} detail={}",
                scopeId, exc.code(), requestId, exc.message());
            if (DEPLOY_MODE_ROUTING.equals(deployMode)) {
                throw new NoPodAvailable(routingExhaustedMessage(scopeId), Errors.DEFAULT_RETRY_AFTER, exc);
            }
            throw new NoPodAvailable(
                "scope " + scopeId + " reached max_pods=" + template.maxPods(), Errors.DEFAULT_RETRY_AFTER, exc);
        } catch (DeployFailed exc) {
            LOG.warn("acquire mapped to NO_POD_AVAILABLE: scope={} mapped_from={} request_id={} detail={}",
                scopeId, exc.code(), requestId, exc.message());
            throw new NoPodAvailable(
                "deploy failed for scope " + scopeId + ": " + exc.message(), Errors.DEFAULT_RETRY_AFTER, exc);
        }
        String podId = String.valueOf(acquired.get("pod_id"));
        String sseUrl = String.valueOf(acquired.get("pod_sse_url"));
        if (LOG.isInfoEnabled()) {
            LOG.info("route acquired pod: scope={} pod={} duration_ms={}", scopeId, podId, fmtMillis(t0));
        }
        return new String[] {podId, sseUrl};
    }

    private static String routingExhaustedMessage(String scopeId) {
        // Client-visible text kept verbatim from Python: "external supply pool of scope X exhausted
        // (routing mode), scale the StatefulSet and register new pods"
        return "scope " + scopeId + " 外部供给池已耗尽（routing 模式），请扩容 StatefulSet 并注册新 Pod";
    }

    // -------------------------------------------------------------- rebind

    /**
     * Back-fill of the real id after session.create: atomically moves the slot of the temporary key to
     * the real id.
     *
     * <p>The gateway calls this <b>before</b> handing the create response back to the caller (ordering
     * guarantee: when the client gets the real id the rebind is done, chat.send cannot overtake it). An
     * empty {@code toSessionId} means eviction (a failed create releases the slot immediately instead of
     * waiting for session_ttl).
     *
     * <p>Idempotency comes from the Lua semantics (missing from: noop; to already bound: overtaken, only
     * from is cleared), not from a request_id cache - a single EVAL has no replay side effects.
     *
     * @param requestId request id (logging only)
     * @param fromSessionId temporary session key
     * @param toSessionId real session id, {@code null}/blank for eviction
     * @return {@code {action, scope_id, pod_id, remaining}}
     * @throws InvalidParams for a missing or key-unsafe id
     */
    public Map<String, Object> rebind(String requestId, String fromSessionId, String toSessionId) {
        if (isEmpty(fromSessionId)) {
            throw new InvalidParams("rebind requires from_session_id");
        }
        if (Util.keyUnsafe(fromSessionId)) {
            throw new InvalidParams("from_session_id must not contain '{' or '}': " + pyRepr(fromSessionId));
        }
        String toSid = toSessionId == null ? "" : toSessionId.strip();
        if (!toSid.isEmpty() && Util.keyUnsafe(toSid)) {
            // "to" also goes into key names (session:{to}) and must pass the same-slot check
            throw new InvalidParams("to_session_id must not contain '{' or '}': " + pyRepr(toSid));
        }
        Map<String, ?> result = state.rebind(fromSessionId, toSid, nowTs(), defaultSessionTtl);
        // Lifecycle event (not a hot path): INFO to align with the gateway-side create log
        LOG.info("rebind: action={} from={} to={} scope={} pod={} remaining={} request_id={}",
            result.get("action"), fromSessionId, toSid.isEmpty() ? "(evict)" : toSid,
            str(result.get("scope_id")).isEmpty() ? "-" : result.get("scope_id"),
            str(result.get("pod_id")).isEmpty() ? "-" : result.get("pod_id"),
            result.get("remaining"), requestId);
        return new LinkedHashMap<>(result);
    }

    // -------------------------------------------------------------- touch

    /**
     * Keep-alive / EOS: refreshes the ageing timer.
     *
     * @param sessionId session id
     * @return {@code false} when the session expired or does not exist (the gateway then routes again)
     * @throws InvalidParams for a missing or key-unsafe id
     */
    public boolean touch(String sessionId) {
        if (isEmpty(sessionId)) {
            throw new InvalidParams("touch requires session_id");
        }
        if (Util.keyUnsafe(sessionId)) {
            throw new InvalidParams("session_id must not contain '{' or '}': " + pyRepr(sessionId));
        }
        boolean touched = state.touch(sessionId, nowTs(), defaultSessionTtl).touched();
        if (touched) {
            LOG.debug("touch: session={} touched={} ttl={}", sessionId, "True", defaultSessionTtl);
        } else {
            // Miss = session expired / missing, the gateway falls back to route again - must be visible
            // at production INFO (entry point for expiry storms); the hit path stays DEBUG to avoid
            // keep-alive noise
            LOG.info("touch missed: session={} ttl={}", sessionId, defaultSessionTtl);
        }
        return touched;
    }

    // -------------------------------------------------------------- helpers

    private long nowTs() {
        // util.now_ts(): Unix seconds as int
        return clock.instant().getEpochSecond();
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static boolean isAsciiDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int parsePositive(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException exc) {
            // Python int() is unbounded; an overflowing TTL degrades to "not usable"
            LOG.debug("stored session_ttl not parseable as int: {}", digits, exc);
            return 0;
        }
    }

    private static String fmt0(double value) {
        return String.format(Locale.ROOT, "%.0f", value);
    }

    private static String fmtMillis(long startNanos) {
        return String.format(Locale.ROOT, "%.1f", (System.nanoTime() - startNanos) / NANOS_PER_MILLI);
    }

    /**
     * Python {@code repr()} of an optional string ({@code None} or a quoted literal).
     *
     * @param value value
     * @return the repr text
     */
    static String pyRepr(String value) {
        if (value == null) {
            return "None";
        }
        char quote = value.indexOf('\'') >= 0 && value.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder sb = new StringBuilder(value.length() + 2).append(quote);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\\') {
                sb.append("\\\\");
            } else if (ch == quote) {
                sb.append('\\').append(ch);
            } else if (ch == '\n') {
                sb.append("\\n");
            } else if (ch == '\r') {
                sb.append("\\r");
            } else if (ch == '\t') {
                sb.append("\\t");
            } else {
                sb.append(ch);
            }
        }
        return sb.append(quote).toString();
    }

    private static String pyReprList(Set<String> values) {
        List<String> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        List<String> parts = new ArrayList<>(sorted.size());
        for (String value : sorted) {
            parts.add(pyRepr(value));
        }
        return "[" + String.join(", ", parts) + "]";
    }
}
