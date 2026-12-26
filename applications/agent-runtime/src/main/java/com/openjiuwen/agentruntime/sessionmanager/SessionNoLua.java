/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;

import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.runtime.service.context.RedisCompat;

/**
 * Port of agent_runtime/session_manager/no_lua.py: the Lua-free implementation of the Session
 * Manager Lua scripts (WATCH/MULTI/EXEC, for environments where EVAL is disabled).
 *
 * <p>Design constraints (one-to-one with {@code lua_scripts.py}; reviews index by script name):
 * <ul>
 * <li><b>Same arguments, same return</b>: every handler takes exactly the Lua ARGV order (without
 * the key prefix, which is ARGV[1] at the eval exit; here {@link SMKeys} builds the full keys) and
 * returns the same flat string list, so the facade parses both paths unchanged;</li>
 * <li><b>Strong consistency pattern</b>: read-decide-write is always "pre-read, WATCH the keys the
 * decision depends on, re-read the critical premises, MULTI the write set, EXEC". A watched key
 * rewritten concurrently before commit aborts the transaction ({@link WatchError}) and the call
 * retries with jittered backoff; pure write-set scripts use MULTI/EXEC only (a Redis transaction is
 * itself atomic). Concurrency semantics are equivalent to Lua's single-threaded serialization (no
 * oversell, no broken affinity, no leaked quota); the only difference is the tiny window where the
 * process crashes between an independent command and EXEC, which the sweeper/reconcile cycles
 * self-heal;</li>
 * <li><b>Key layout unchanged</b>: the whole SM key space sits in the {@code {session_manager}}
 * hash tag (one slot), so WATCH/MULTI/EXEC also hold under Redis Cluster (same-slot cluster
 * transactions; cross-slot is rejected client-side).</li>
 * </ul>
 *
 * <p>Not a Spring bean: {@code SessionState} constructs one instance per state object, as in
 * Python.
 *
 * @since 2026-12-18
 */
public class SessionNoLua {

    /**
     * Hot paths (route/touch/rebind) get more attempts and a larger backoff cap; warm/cold paths
     * converge fast. The route WATCH is a scope-level hot spot (every placement commit SADDs
     * scope:sessions and kicks all competitors - an optimistic-lock thundering herd); with 40
     * concurrent requests on a real environment 8 x [0, 50 ms) could still be exhausted, so the hot
     * path uses the wider 12 x [0, 120 ms) (normally one pass with zero contention; only storms use
     * it all).
     */
    static final int HOT_ATTEMPTS = 12;

    private static final double HOT_BASE_MS = 5.0;

    private static final double HOT_CAP_MS = 120.0;

    private static final int WARM_ATTEMPTS = 5;

    private static final double DEFAULT_BASE_MS = 2.0;

    private static final double DEFAULT_CAP_MS = 50.0;

    private static final int DEFAULT_TTL = 60;

    /** Fall-through re-entry sentinel after rubble self-clean (route_place only, Lua fall-through). */
    private static final List<String> REDO = Collections.unmodifiableList(new ArrayList<>());

    /** "No existing binding" sentinel of the binding phase (Python returns None). */
    static final List<String> NO_BINDING = Collections.unmodifiableList(new ArrayList<>());

    private final RedisOperations<String, String> redis;

    private final SMKeys k;

    /** In-process per-scope serialization locks of the placement branch (see placementLock). */
    private final Map<String, ReentrantLock> placeLocks = new ConcurrentHashMap<>();

    /**
     * Creates the Lua-free implementation.
     *
     * @param redis Redis client (a {@code StringRedisTemplate})
     * @param keys SM key builder
     */
    public SessionNoLua(RedisOperations<String, String> redis, SMKeys keys) {
        this.redis = redis;
        this.k = keys;
    }

    /**
     * Dispatches a Lua script (by its source text) to the equivalent WATCH/MULTI/EXEC handler.
     *
     * @param script Lua source (one of the {@code LuaScripts.LUA_*} constants)
     * @param args the Lua ARGV after the prefix
     * @return the flat string list the script would return
     */
    public List<String> dispatch(String script, Object... args) {
        BiFunction<SessionNoLua, Object[], List<String>> handler = Handlers.BY_SCRIPT.get(script);
        if (handler == null) {
            // Programming-error guard: a new Lua script without a matching no-Lua implementation
            // fails loudly.
            throw new IllegalStateException(
                "no-Lua implementation missing (new script not adapted): script=" + State.scriptTag(script));
        }
        List<String> ret = handler.apply(this, args == null ? new Object[0] : args);
        return new ArrayList<>(ret);
    }

    /**
     * WatchError optimistic retry (full-jitter backoff); rethrows when exhausted (hot path maps to
     * 503, periodic callers retry on the next tick).
     */
    private <T> T retry(Supplier<T> fn, int attempts, double baseMs, double capMs) {
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                return fn.get();
            } catch (WatchError exc) {
                if (attempt == attempts - 1) {
                    throw exc;
                }
                sleepSeconds(RedisCompat.backoffDelay(attempt, baseMs, capMs));
            }
        }
        throw new WatchError("retry attempts exhausted");
    }

    // ------------------------------------------------------------------ step 6: hot path

    /**
     * In-process per-scope serialization lock of the placement branch.
     *
     * <p>Optimistic-lock herd observed on a real cluster with 40 concurrent requests: every
     * placement commit SADDs scope:sessions and kicks the WATCH of <b>all</b> competitors - 40
     * tasks trampled each other 349 times, and 18 tasks exhausted all 12 retries (under cooperative
     * scheduling the losers always queue last). The storm is mainly in-process concurrency: with the
     * placement branch serialized in-process, WATCH only has to cope with cross-replica races
     * (single-digit replicas, optimistic retries converge). The lock only constrains this state
     * instance (production has one SessionState per process); test topologies with several states
     * on one Redis fall back to the purely optimistic path, covered by retries.
     */
    private ReentrantLock placementLock(String scopeId) {
        return placeLocks.computeIfAbsent(scopeId, ignored -> new ReentrantLock());
    }

    /**
     * LUA_ROUTE_PLACE equivalent: the atomic core of route (affinity / gates / first-fit / commit).
     *
     * <p>Two phases:
     * <ul>
     * <li>Binding phase (narrow WATCH: session key + affinity Pod info): an affinity hit only
     * renews (scenario A); an expired or dead binding is lazily reclaimed and {@code rebind} is
     * returned so the caller retries with a first-fit result (no placement inside this call; scope
     * affinity is kept, 2026-09-scope-affinity-hold); after rubble self-clean the call falls
     * through to a fresh placement.</li>
     * <li>Placement phase (in-process per-scope lock + minimal WATCH set, pre-read / re-read /
     * commit): the triple gate (scope_cc / pod_cc / max_pods) and the "written in four places"
     * invariant are strongly checked through the WATCH loop - any concurrent placement SADDs
     * scope:sessions, causing a WatchError retry, so the gates can never oversell. Deviation: under
     * concurrency first-fit may pick a Pod later in join order (a slight fairness skew, not an
     * invariant - Lua itself is just an arbitrary serial order).</li>
     * </ul>
     *
     * @param sessionId session id
     * @param scopeId scope id
     * @param expiryTs new expiry timestamp
     * @param sessionTtl session TTL in seconds
     * @param scopeCc scope concurrency gate
     * @param podCc pod concurrency gate
     * @param maxPods max pods of the scope
     * @param now current timestamp
     * @return {@code [action, pod_id]}
     */
    public List<String> routePlace(String sessionId, String scopeId, Object expiryTs, Object sessionTtl,
                                   Object scopeCc, Object podCc, Object maxPods, Object now) {
        long expiry = intArg(expiryTs);
        long sttl = intArg(sessionTtl);
        long scopeConcurrency = intArg(scopeCc);
        long podConcurrency = intArg(podCc);
        long maxPodCount = intArg(maxPods);
        long nowTs = intArg(now);
        String skey = k.session(sessionId);

        for (int attempt = 0; attempt < HOT_ATTEMPTS; attempt++) {
            try {
                List<String> binding = bindingAttempt(skey, sessionId, scopeId, expiry, sttl, nowTs);
                if (binding == NO_BINDING) {
                    // No existing binding: placement phase (in-process serial + optimistic commit)
                    ReentrantLock lock = placementLock(scopeId);
                    lock.lock();
                    try {
                        return placementAttempt(skey, sessionId, scopeId, expiry, sttl,
                            scopeConcurrency, podConcurrency, maxPodCount);
                    } finally {
                        lock.unlock();
                    }
                }
                if (binding != REDO) {
                    return binding;
                }
            } catch (WatchError exc) {
                if (attempt == HOT_ATTEMPTS - 1) {
                    throw exc;
                }
            }
            sleepSeconds(RedisCompat.backoffDelay(attempt, HOT_BASE_MS, HOT_CAP_MS));
        }
        // Contention-storm backstop (503 fast failure)
        throw new WatchError("route_place watch contention exhausted: sid=" + sessionId);
    }

    /**
     * Binding phase: returns refresh/rebind/REDO; NO_BINDING = no binding (go to placement).
     * Package-private so tests can rig contention, as the Python suite monkeypatches it.
     */
    List<String> bindingAttempt(String skey, String sid, String scope, long expiry, long sttl,
                                        long now) {
        return session(ops -> {
            ops.watch(skey);
            Map<String, String> m = hashEntries(ops, skey);
            if (m.isEmpty()) {
                ops.unwatch();
                return NO_BINDING;
            }
            // Rubble self-defence: a half-built hash missing scope/pod/expiry is self-cleaned and
            // the call falls through to a fresh placement.
            if (m.get("scope_id") == null || m.get("pod_id") == null || m.get("expiry") == null) {
                ops.multi();
                ops.opsForZSet().remove(k.sessionExpiry(), sid);
                ops.delete(skey);
                execOrWatchError(ops);
                return REDO;
            }
            String boundPod = m.get("pod_id");
            String infoKey = k.podInfo(scope, boundPod);
            // Affinity hit, not expired and the Pod registration still exists: renew only
            // (scenario A). Liveness uses HLEN rather than EXISTS: on a cluster pipeline EXISTS is a
            // splittable multi-key command that is not executed immediately before MULTI; only
            // single-key commands (HLEN/GET/SCARD/HGETALL...) take the immediate path.
            if (scope.equals(m.get("scope_id")) && Long.parseLong(m.get("expiry").trim()) > now) {
                ops.watch(infoKey);
                if (Util.toInt(ops.opsForHash().size(infoKey)) > 0) {
                    Map<String, String> renew = new LinkedHashMap<>();
                    renew.put("expiry", String.valueOf(expiry));
                    renew.put("session_ttl", String.valueOf(sttl));
                    ops.multi();
                    ops.opsForHash().putAll(skey, renew);
                    ops.opsForZSet().add(k.sessionExpiry(), sid, (double) expiry);
                    execOrWatchError(ops);
                    return List.of("refresh", boundPod);
                }
            }
            // Expired / Pod registration gone / scope differs: lazily reclaim the old binding
            String oldScope = m.get("scope_id");
            ops.multi();
            ops.opsForSet().remove(k.scopeSessions(oldScope), sid);
            ops.opsForSet().remove(k.podSessions(oldScope, boundPod), sid);
            ops.opsForZSet().remove(k.sessionExpiry(), sid);
            ops.delete(skey);
            execOrWatchError(ops);
            return List.of("rebind", "");
        });
    }

    /**
     * Placement phase: pre-read decision, minimal WATCH set re-read, atomic commit.
     *
     * <p>The in-process lock already removed the local herd; WATCH only guards against other
     * replicas/writers, and skey is watched too (defence against a concurrent binding creation for
     * the same sid). If the chosen Pod fills up between the re-reads, a WatchError is thrown so the
     * outer loop re-solves (no oversell). Package-private so tests can rig contention.
     */
    List<String> placementAttempt(String skey, String sid, String scope, long expiry, long sttl,
                                          long scopeCc, long podCc, long maxPods) {
        String scopeSessions = k.scopeSessions(scope);
        String scopePods = k.scopePods(scope);
        // Pre-read (plain reads, no in-process contention under the lock): gate short-circuit and
        // first-fit decision
        if (Util.toInt(redis.opsForSet().size(scopeSessions)) >= scopeCc) {
            return List.of("scope_full", "");
        }
        Set<String> podSet = redis.opsForZSet().range(scopePods, 0, -1);
        List<String> pods = podSet == null ? List.of() : new ArrayList<>(podSet);
        String chosen = "";
        for (String pod : pods) {
            if (Util.toInt(redis.opsForSet().size(k.podSessions(scope, pod))) < podCc) {
                chosen = pod;
                break;
            }
        }
        if (chosen.isEmpty()) {
            // All existing Pods are full: at max_pods -> scope_full; otherwise need_acquire
            if (pods.size() >= maxPods) {
                return List.of("scope_full", "");
            }
            return List.of("need_acquire", "");
        }
        String chosenPod = chosen;
        String chosenSessions = k.podSessions(scope, chosenPod);
        return session(ops -> {
            ops.watch(List.of(skey, scopeSessions, scopePods, chosenSessions));
            // Authoritative re-read: gates (scope count + chosen Pod capacity)
            if (Util.toInt(ops.opsForSet().size(scopeSessions)) >= scopeCc) {
                ops.unwatch();
                return List.of("scope_full", "");
            }
            if (Util.toInt(ops.opsForSet().size(chosenSessions)) >= podCc) {
                // Filled between the re-reads: the outer loop re-solves (no oversell)
                ops.unwatch();
                throw new WatchError("chosen pod filled during recheck: pod=" + chosenPod);
            }
            Map<String, String> binding = new LinkedHashMap<>();
            binding.put("scope_id", scope);
            binding.put("pod_id", chosenPod);
            binding.put("expiry", String.valueOf(expiry));
            binding.put("session_ttl", String.valueOf(sttl));
            ops.multi();
            ops.opsForSet().add(scopeSessions, sid);
            ops.opsForSet().add(chosenSessions, sid);
            ops.opsForHash().putAll(skey, binding);
            ops.opsForZSet().add(k.sessionExpiry(), sid, (double) expiry);
            ops.delete(k.podIdleNotified(scope, chosenPod));
            execOrWatchError(ops);
            return List.of("placed", chosenPod);
        });
    }

    /**
     * LUA_EVICT equivalent: the single session-removal primitive (delete from all four places,
     * idempotent).
     *
     * <p>WATCH skey covers the identity decision: a concurrent evict/rebind/touch rewriting or
     * deleting that hash triggers a WatchError and a re-read retry (empty -> noop, equivalent to
     * Lua serialization). {@code remaining} comes from the trailing SCARD of the MULTI, taken from
     * the EXEC reply (self-consistent inside the transaction).
     *
     * @param sessionId session id
     * @return {@code [action, scope_id, pod_id, remaining]}
     */
    public List<String> evict(String sessionId) {
        String skey = k.session(sessionId);
        return retry(() -> session(ops -> {
            ops.watch(skey);
            Map<String, String> m = hashEntries(ops, skey);
            if (m.isEmpty()) {
                ops.unwatch();
                return List.of("noop", "", "", "0");
            }
            String scope = m.get("scope_id");
            String pod = m.get("pod_id");
            if (scope == null || pod == null) {
                // Rubble self-clean (not raised: one bad key must not crash-loop the expiry pass)
                ops.multi();
                ops.opsForZSet().remove(k.sessionExpiry(), sessionId);
                ops.delete(skey);
                execOrWatchError(ops);
                return List.of("rubble", "", "", "0");
            }
            String podSessions = k.podSessions(scope, pod);
            ops.multi();
            ops.opsForSet().remove(k.scopeSessions(scope), sessionId);
            ops.opsForSet().remove(podSessions, sessionId);
            ops.opsForZSet().remove(k.sessionExpiry(), sessionId);
            ops.delete(skey);
            ops.opsForSet().size(podSessions);
            List<Object> resp = execOrWatchError(ops);
            return List.of("evicted", scope, pod, String.valueOf(Util.toInt(last(resp))));
        }), WARM_ATTEMPTS, DEFAULT_BASE_MS, DEFAULT_CAP_MS);
    }

    /**
     * LUA_REBIND equivalent with the default TTL of 60 seconds.
     *
     * @param fromId temporary routing key
     * @param toId real session id ({@code ""} = evict)
     * @param now current timestamp
     * @return {@code [action, scope_id, pod_id, remaining]}
     */
    public List<String> rebind(String fromId, String toId, Object now) {
        return rebind(fromId, toId, now, DEFAULT_TTL);
    }

    /**
     * LUA_REBIND equivalent: atomic rebinding of a temporary routing key (five outcomes).
     *
     * <p>WATCH {from key, to key, bound Pod info} (watched in two steps, each before the read its
     * decision depends on): the "to occupied" decision (overtaken) and the registration liveness
     * decision (evicted) are both re-read under WATCH, equivalent to the Lua CAS serialization. The
     * four-place invariant moves as one transaction (rebound); {@code remaining} comes from the
     * trailing SCARD of the MULTI.
     *
     * @param fromId temporary routing key
     * @param toId real session id ({@code ""} = evict)
     * @param now current timestamp
     * @param defaultTtl TTL used when the stored session_ttl is unusable
     * @return {@code [action, scope_id, pod_id, remaining]}
     */
    public List<String> rebind(String fromId, String toId, Object now, Object defaultTtl) {
        long nowTs = intArg(now);
        long fallbackTtl = intArg(defaultTtl);
        String fkey = k.session(fromId);

        return retry(() -> session(ops -> {
            ops.watch(fkey);
            Map<String, String> m = hashEntries(ops, fkey);
            if (m.isEmpty()) {
                ops.unwatch();
                return List.of("noop", "", "", "0");
            }
            if (m.get("scope_id") == null || m.get("pod_id") == null) {
                // Rubble self-clean (not raised, so the create epilogue cannot fail forever on the
                // same bad key)
                ops.multi();
                ops.opsForZSet().remove(k.sessionExpiry(), fromId);
                ops.delete(fkey);
                execOrWatchError(ops);
                return List.of("rubble", "", "", "0");
            }
            String scope = m.get("scope_id");
            String pod = m.get("pod_id");

            // Empty "to" = evict (release the slot at once when create failed); to == from is
            // idempotent
            if (toId.isEmpty() || toId.equals(fromId)) {
                if (toId.isEmpty()) {
                    String remaining = clearFrom(ops, fromId, fkey, scope, pod, true);
                    return List.of("evicted", scope, pod, remaining);
                }
                ops.unwatch();
                return List.of("noop", scope, pod, "0");
            }

            String tkey = k.session(toId);
            ops.watch(tkey);
            // "to" already has a binding (the first chat.send placed it first): keep "to", only
            // clear "from" (existence via HLEN - EXISTS is not executed immediately before MULTI on
            // a cluster pipeline, see bindingAttempt)
            if (Util.toInt(ops.opsForHash().size(tkey)) > 0) {
                String remaining = clearFrom(ops, fromId, fkey, scope, pod, true);
                return List.of("overtaken", scope, pod, remaining);
            }
            // Bound Pod registration is gone (notify_pod_dead cleanup window) -> evicted
            String infoKey = k.podInfo(scope, pod);
            ops.watch(infoKey);
            if (Util.toInt(ops.opsForHash().size(infoKey)) == 0) {
                String remaining = clearFrom(ops, fromId, fkey, scope, pod, false);
                return List.of("evicted", scope, pod, remaining);
            }

            // Move: the four-place invariant moves from -> to as a whole with a TTL refresh
            // (including the revival case where "from" expired but was not swept yet); scope/pod
            // slot counts are unchanged (one removed, one added)
            long ttl = parseTtl(m.get("session_ttl"), fallbackTtl);
            long newExpiry = nowTs + ttl;
            String podSessions = k.podSessions(scope, pod);
            Map<String, String> binding = new LinkedHashMap<>();
            binding.put("scope_id", scope);
            binding.put("pod_id", pod);
            binding.put("expiry", String.valueOf(newExpiry));
            binding.put("session_ttl", String.valueOf(ttl));
            ops.multi();
            ops.opsForSet().add(k.scopeSessions(scope), toId);
            ops.opsForSet().remove(k.scopeSessions(scope), fromId);
            ops.opsForSet().add(podSessions, toId);
            ops.opsForSet().remove(podSessions, fromId);
            ops.opsForHash().putAll(tkey, binding);
            ops.delete(fkey);
            ops.opsForZSet().remove(k.sessionExpiry(), fromId);
            ops.opsForZSet().add(k.sessionExpiry(), toId, (double) newExpiry);
            ops.delete(k.podIdleNotified(scope, pod));
            ops.opsForSet().size(podSessions);
            List<Object> resp = execOrWatchError(ops);
            return List.of("rebound", scope, pod, String.valueOf(Util.toInt(last(resp))));
        }), HOT_ATTEMPTS, HOT_BASE_MS, HOT_CAP_MS);
    }

    /** Clears the "from" binding from all four places; returns the remaining pod count or "0". */
    private String clearFrom(RedisOperations<String, String> ops, String fromId, String fkey, String scope,
                             String pod, boolean withRemaining) {
        String podSessions = k.podSessions(scope, pod);
        ops.multi();
        ops.opsForSet().remove(k.scopeSessions(scope), fromId);
        ops.opsForSet().remove(podSessions, fromId);
        ops.opsForZSet().remove(k.sessionExpiry(), fromId);
        ops.delete(fkey);
        if (withRemaining) {
            ops.opsForSet().size(podSessions);
            List<Object> resp = execOrWatchError(ops);
            return String.valueOf(Util.toInt(last(resp)));
        }
        execOrWatchError(ops);
        return "0";
    }

    /**
     * LUA_TOUCH equivalent with the default TTL of 60 seconds.
     *
     * @param sessionId session id
     * @param now current timestamp
     * @return {@code ["true"|"false", pod_id]}
     */
    public List<String> touch(String sessionId, Object now) {
        return touch(sessionId, now, DEFAULT_TTL);
    }

    /**
     * LUA_TOUCH equivalent: keep-alive renewal (an expired session is lazily evicted on the spot).
     *
     * <p>WATCH skey covers every decision (identity / expiry / session_ttl all live in that hash):
     * evict/rebind always DEL that key and route/refresh always HSET it, so any concurrent
     * lifecycle write triggers a retry with re-read at EXEC. session_ttl is read in place (no
     * dependency on scope:config).
     *
     * @param sessionId session id
     * @param now current timestamp
     * @param defaultTtl TTL used when the stored session_ttl is unusable
     * @return {@code ["true"|"false", pod_id]}
     */
    public List<String> touch(String sessionId, Object now, Object defaultTtl) {
        long nowTs = intArg(now);
        long fallbackTtl = intArg(defaultTtl);
        String skey = k.session(sessionId);

        return retry(() -> session(ops -> {
            ops.watch(skey);
            Map<String, String> m = hashEntries(ops, skey);
            if (m.isEmpty()) {
                ops.unwatch();
                return List.of("false", "");
            }
            // Rubble self-clean (the Java counterpart of the Lua runtime error on a nil tonumber
            // comparison) -> report absent, the gateway falls back to a fresh route
            if (m.get("scope_id") == null || m.get("pod_id") == null || m.get("expiry") == null) {
                ops.multi();
                ops.opsForZSet().remove(k.sessionExpiry(), sessionId);
                ops.delete(skey);
                execOrWatchError(ops);
                return List.of("false", "");
            }
            // Lazy backstop: already expired -> evict on the spot
            if (Long.parseLong(m.get("expiry").trim()) <= nowTs) {
                ops.multi();
                ops.opsForSet().remove(k.scopeSessions(m.get("scope_id")), sessionId);
                ops.opsForSet().remove(k.podSessions(m.get("scope_id"), m.get("pod_id")), sessionId);
                ops.opsForZSet().remove(k.sessionExpiry(), sessionId);
                ops.delete(skey);
                execOrWatchError(ops);
                return List.of("false", "");
            }
            long ttl = parseTtl(m.get("session_ttl"), fallbackTtl);
            long newExpiry = nowTs + ttl;
            ops.multi();
            ops.opsForHash().put(skey, "expiry", String.valueOf(newExpiry));
            ops.opsForZSet().add(k.sessionExpiry(), sessionId, (double) newExpiry);
            execOrWatchError(ops);
            return List.of("true", m.get("pod_id"));
        }), HOT_ATTEMPTS, HOT_BASE_MS, HOT_CAP_MS);
    }

    // ------------------------------------------------------------------ step 5: warm path

    /**
     * LUA_SWEEP_IDLE_NOTIFY equivalent: atomic empty-Pod decision + NX dedup + removal from the
     * candidates.
     *
     * <p>WATCH {pod:sessions, scope:pods} + re-read SCARD==0 + MULTI (SET NX dedup marker + ZREM
     * out of first-fit); the SET NX result is judged from the EXEC reply (losing to a concurrent
     * notifier -> false). If route places a session on that Pod between the re-read and EXEC,
     * pod:sessions changes, a WatchError retry follows and SCARD != 0 gives false - this closes the
     * "route picks directly inside the reclaim window" race (race A), equivalent to Lua.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return {@code ["true"|"false"]}
     */
    public List<String> sweepIdleNotify(String scopeId, String podId) {
        String podSessions = k.podSessions(scopeId, podId);
        String scopePods = k.scopePods(scopeId);
        String notifiedKey = k.podIdleNotified(scopeId, podId);

        return retry(() -> session(ops -> {
            ops.watch(List.of(podSessions, scopePods));
            if (Util.toInt(ops.opsForSet().size(podSessions)) != 0) {
                ops.unwatch();
                return List.of("false");
            }
            ops.multi();
            ops.opsForValue().setIfAbsent(notifiedKey, "1", 60, TimeUnit.SECONDS);
            ops.opsForZSet().remove(scopePods, podId);
            List<Object> resp = execOrWatchError(ops);
            // SET NX failed (EXEC reply false/null) = already notified within the 60 s dedup window
            return truthy(resp.get(0)) ? List.of("true") : List.of("false");
        }), WARM_ATTEMPTS, DEFAULT_BASE_MS, DEFAULT_CAP_MS);
    }

    // ------------------------------------------------------------------ step 4: cold path

    /**
     * LUA_REGISTER_POD equivalent: write the three registration places + join order (invariant 5).
     *
     * <p>seq comes from an independent INCR (atomic single command); a crash between INCR and MULTI
     * only leaves a seq gap - join order only has to be monotonic, gaps are harmless. Pure
     * write-set MULTI (an idempotent replay overwrites ZADD/HSET like Lua), no WATCH needed.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @param sseUrl SSE URL of the Pod
     * @param deployVer deploy version of the Pod
     * @return {@code ["ok"]}
     */
    public List<String> registerPod(String scopeId, String podId, String sseUrl, String deployVer) {
        Long seq = redis.opsForValue().increment(k.scopePodSeq(scopeId));
        double score = seq == null ? 0.0 : seq.doubleValue();
        Map<String, String> info = new LinkedHashMap<>();
        info.put("sse_url", sseUrl);
        info.put("deploy_ver", deployVer);
        session(ops -> {
            ops.multi();
            ops.opsForZSet().add(k.scopePods(scopeId), podId, score);
            ops.opsForHash().putAll(k.podInfo(scopeId, podId), info);
            ops.opsForSet().add(k.podsRegistered(), scopeId + ":" + podId);
            ops.opsForSet().add(k.podScopes(podId), scopeId);
            ops.delete(k.podIdleNotified(scopeId, podId));
            return ops.exec();
        });
        return List.of("ok");
    }

    /**
     * LUA_CLEANUP_POD equivalent: clears every registration of this (scope, pod) (idempotent pure
     * write set).
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return {@code ["ok"]}
     */
    public List<String> cleanupPod(String scopeId, String podId) {
        session(ops -> {
            ops.multi();
            ops.opsForZSet().remove(k.scopePods(scopeId), podId);
            ops.delete(List.of(
                k.podSessions(scopeId, podId),
                k.podInfo(scopeId, podId),
                k.podIdleNotified(scopeId, podId)));
            ops.opsForSet().remove(k.podsRegistered(), scopeId + ":" + podId);
            ops.opsForSet().remove(k.podScopes(podId), scopeId);
            return ops.exec();
        });
        return List.of("ok");
    }

    // ------------------------------------------------------------------ helpers

    /** Runs {@code body} on one bound connection (the Python {@code pipeline(transaction=True)}). */
    private <T> T session(Function<RedisOperations<String, String>, T> body) {
        return redis.execute(new SessionCallback<T>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> T execute(RedisOperations<K, V> operations) {
                return body.apply((RedisOperations<String, String>) operations);
            }
        });
    }

    /** HGETALL as a String map (empty when the key does not exist). */
    private static Map<String, String> hashEntries(RedisOperations<String, String> ops, String key) {
        Map<Object, Object> raw = ops.opsForHash().entries(key);
        Map<String, String> m = new HashMap<>();
        if (raw != null) {
            raw.forEach((field, value) -> m.put(String.valueOf(field), value == null ? null : String.valueOf(value)));
        }
        return m;
    }

    /** EXEC; an aborted transaction (watched key changed) is raised as {@link WatchError}. */
    private static List<Object> execOrWatchError(RedisOperations<String, String> ops) {
        List<Object> resp = ops.exec();
        if (RedisCompat.execAborted(resp)) {
            throw new WatchError("Watched variable changed.");
        }
        return resp;
    }

    /**
     * Last EXEC reply (the trailing SCARD). Spring drops status replies such as HMSET's "OK" from
     * the converted EXEC list, so the trailing position is used instead of the Python index.
     */
    private static Object last(List<Object> resp) {
        return resp.get(resp.size() - 1);
    }

    /** Python truthiness of an EXEC reply element (SET NX: true/"OK" on success). */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.longValue() != 0;
        }
        return !String.valueOf(value).isEmpty();
    }

    /** {@code int(m["session_ttl"])} with fallback on TypeError/ValueError. */
    private static long parseTtl(String raw, long fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException exc) {
            return fallback;
        }
    }

    /** Python {@code int(x)} of a Lua ARGV value (number or numeric string). */
    private static long intArg(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            throw new IllegalArgumentException("int() argument must be a number or string, not None");
        }
        return Long.parseLong(String.valueOf(value).trim());
    }

    private static String strArg(Object[] args, int index) {
        requireArgs(args, index + 1);
        return args[index] == null ? "" : String.valueOf(args[index]);
    }

    private static void requireArgs(Object[] args, int count) {
        if (args.length < count) {
            throw new IllegalArgumentException(
                "no-Lua handler expects at least " + count + " arguments, got " + args.length);
        }
    }

    private static void sleepSeconds(double seconds) {
        long nanos = (long) (seconds * 1_000_000_000L);
        if (nanos <= 0) {
            return;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted during WATCH retry backoff", exc);
        }
    }

    /**
     * Port of agent_runtime/session_manager/no_lua.py ({@code _HANDLERS}): Lua source to handler
     * dispatch table, built lazily on first use.
     */
    private static final class Handlers {
        static final Map<String, BiFunction<SessionNoLua, Object[], List<String>>> BY_SCRIPT;

        static {
            Map<String, BiFunction<SessionNoLua, Object[], List<String>>> byScript = new HashMap<>();
            byScript.put(LuaScripts.LUA_ROUTE_PLACE, (self, a) -> {
                requireArgs(a, 8);
                return self.routePlace(strArg(a, 0), strArg(a, 1), a[2], a[3], a[4], a[5], a[6], a[7]);
            });
            byScript.put(LuaScripts.LUA_EVICT, (self, a) -> self.evict(strArg(a, 0)));
            byScript.put(LuaScripts.LUA_REBIND, (self, a) -> {
                requireArgs(a, 3);
                return a.length > 3
                    ? self.rebind(strArg(a, 0), strArg(a, 1), a[2], a[3])
                    : self.rebind(strArg(a, 0), strArg(a, 1), a[2]);
            });
            byScript.put(LuaScripts.LUA_TOUCH, (self, a) -> {
                requireArgs(a, 2);
                return a.length > 2 ? self.touch(strArg(a, 0), a[1], a[2]) : self.touch(strArg(a, 0), a[1]);
            });
            byScript.put(LuaScripts.LUA_SWEEP_IDLE_NOTIFY,
                (self, a) -> self.sweepIdleNotify(strArg(a, 0), strArg(a, 1)));
            byScript.put(LuaScripts.LUA_REGISTER_POD,
                (self, a) -> self.registerPod(strArg(a, 0), strArg(a, 1), strArg(a, 2), strArg(a, 3)));
            byScript.put(LuaScripts.LUA_CLEANUP_POD, (self, a) -> self.cleanupPod(strArg(a, 0), strArg(a, 1)));
            BY_SCRIPT = Collections.unmodifiableMap(byScript);
        }

        private Handlers() {
        }
    }

    /**
     * Port of agent_runtime/session_manager/no_lua.py (redis-py {@code WatchError}): a watched key
     * changed before EXEC, or optimistic retries were exhausted under contention.
     */
    public static class WatchError extends ConcurrencyFailureException {
        private static final long serialVersionUID = 1L;

        /**
         * Creates the error.
         *
         * @param message detail message
         */
        public WatchError(String message) {
            super(message);
        }
    }
}
