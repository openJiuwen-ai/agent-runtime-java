/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;

import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.sessionmanager.SessionNoLua.WatchError;
import com.openjiuwen.runtime.service.context.RedisCompat;

/**
 * Port of agent_runtime/resource_manager/no_lua.py: the Lua-free implementation of the Resource
 * Manager Lua scripts (WATCH/MULTI/EXEC, for environments where EVAL is disabled).
 *
 * <p>Design and equivalence constraints are the same as {@code session_manager/no_lua.py} (same
 * arguments and same return, strong consistency pattern, unchanged key layout; the whole RM key
 * space sits inside the {@code {resource_manager}} hash tag, so every key is in one slot). The
 * RM-specific crash windows and their backstops are described in each handler's comments and in
 * the semantic mapping table of the design document.
 *
 * <p>Not a Spring bean: {@code ResourceState} constructs one instance per state object (it is
 * dispatched through {@code ResourceState.eval}), as in Python.
 */
public class ResourceNoLua {

    private static final int WARM_ATTEMPTS = 5;

    private static final int COLD_ATTEMPTS = 5;

    private static final double DEFAULT_BASE_MS = 2.0;

    private static final double DEFAULT_CAP_MS = 50.0;

    private final RedisOperations<String, String> redis;

    private final RMKeys k;

    /**
     * Creates the Lua-free implementation.
     *
     * @param redis Redis client (a {@code StringRedisTemplate})
     * @param keys RM key builder
     */
    public ResourceNoLua(RedisOperations<String, String> redis, RMKeys keys) {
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
        BiFunction<ResourceNoLua, Object[], List<String>> handler = Handlers.BY_SCRIPT.get(script);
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
     * WatchError optimistic retry (full-jitter backoff); rethrows when exhausted (the acquire chain
     * takes its existing error path).
     *
     * <p>Parity contract with Python {@code _retry}: only {@link WatchError} is retried, at most
     * {@code attempts} times (5 for every RM handler), sleeping {@code backoff_delay(attempt)} =
     * {@code [0, min(2 ms * 2^attempt, 50 ms))} between attempts; the last WatchError is rethrown.
     * Like Python, the RM handlers have no in-process per-scope serialization (only
     * {@code SessionNoLua.routePlace} has one), so parallel callers on one scope may exhaust the
     * budget. The rethrown WatchError is not a connection-level error, so the route handler does not
     * map it to 503 STATE_UNAVAILABLE: it reaches the framework fallback ({@code internal}, 500) in
     * both ports.
     */
    private <T> T retry(Supplier<T> fn, int attempts) {
        return retry(fn, attempts, DEFAULT_BASE_MS, DEFAULT_CAP_MS);
    }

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

    // ------------------------------------------------------------------ step 5: warm path

    /**
     * LUA_ACQUIRE equivalent: warm Pod reuse / capacity gate (including deploying placeholders) /
     * placeholder.
     *
     * <p>Two-stage WATCH: first WATCH the static decision keys (config/idle/pods/deploying/drain),
     * then, after re-reading the current idle members, additionally WATCH each member's info key
     * (WATCH may be issued several times before MULTI). From then on every re-read is under WATCH
     * protection; any concurrent rewrite (registration stamp / PURGE / concurrent acquire pop /
     * placeholder advance) triggers a WatchError at EXEC and a retry, equivalent to Lua's
     * single-threaded serialization.
     *
     * <p>Expired placeholder cleanup (ZREMRANGEBYSCORE) is an independent command before WATCH
     * (idempotent): placeholders that expire between the cleanup and the re-read make the total
     * conservative (possibly max_reached), self-healing on the next tick - a safe-side deviation
     * that never over-allocates.
     *
     * <p>No in-process per-scope lock (same as Python): every committed placeholder or reuse pop
     * aborts the other in-flight transactions of the scope, which then retry within the
     * {@link #retry} budget.
     *
     * @param scopeId scope id
     * @param deployVer expected deploy version
     * @param deployToken placeholder token
     * @param deadline placeholder deadline (seconds timestamp)
     * @param now current timestamp (seconds)
     * @return {@code [action, pod_id, pod_sse_url]}
     */
    public List<String> acquire(String scopeId, String deployVer, String deployToken, Object deadline, Object now) {
        String cfgKey = k.scopeConfig(scopeId);
        String idleKey = k.scopeIdle(scopeId);
        String podsKey = k.scopePods(scopeId);
        String depKey = k.scopeDeploying(scopeId);
        String drainKey = k.scopeDrainUntil(scopeId);
        String declaredKey = k.scopeDeclared(scopeId);
        long deadlineTs = intArg(deadline);

        redis.opsForZSet().removeRangeByScore(depKey, Double.NEGATIVE_INFINITY, intArg(now));

        return retry(() -> session(ops -> {
            ops.watch(List.of(cfgKey, idleKey, podsKey, depKey, drainKey, declaredKey));
            String maxPodsRaw = hget(ops, cfgKey, "max_pods");
            if (maxPodsRaw == null) {
                ops.unwatch();
                return List.of("no_config", "", "");
            }
            String cfgGen = orEmpty(hget(ops, cfgKey, "generation"));
            Set<String> members = ops.opsForSet().members(idleKey);
            List<String> idleNow = new ArrayList<>();
            if (members != null) {
                for (String m : members) {
                    idleNow.add(str(m));
                }
            }
            Collections.sort(idleNow);
            if (!idleNow.isEmpty()) {
                // Dynamic key set gets an additional WATCH (the info re-read is protected by it)
                List<String> infoKeys = new ArrayList<>();
                for (String p : idleNow) {
                    infoKeys.add(k.podInfo(p));
                }
                ops.watch(infoKeys);
            }
            for (String pod : idleNow) {
                String infoKey = k.podInfo(pod);
                // Declared members are exempt from the version/generation filter (same semantics
                // as LUA_ACQUIRE, routing supply mode; see the lua_scripts.py comments). HEXISTS is
                // normalized to a boolean.
                boolean declared = Boolean.TRUE.equals(ops.opsForHash().hasKey(declaredKey, pod));
                String ver = orEmpty(hget(ops, infoKey, "deploy_ver"));
                String gen = orEmpty(hget(ops, infoKey, "generation"));
                if (declared || (ver.equals(deployVer) && gen.equals(cfgGen))) {
                    String url = orEmpty(hget(ops, infoKey, "pod_sse_url"));
                    ops.multi();
                    ops.opsForSet().remove(idleKey, pod);
                    ops.delete(k.podIdleSince(pod));
                    execOrWatchError(ops);
                    return List.of("reuse", pod, url);
                }
            }
            long total = Util.toInt(ops.opsForZSet().zCard(podsKey)) + Util.toInt(ops.opsForZSet().zCard(depKey));
            long cap = Util.toInt(maxPodsRaw);
            // Drain epoch active (sunset drain) -> capacity limit + SURGE_MARGIN(1), aligned with
            // sweeper.DRAIN_SURGE_MARGIN (2026-09-17 graceful drain)
            if (ops.opsForValue().get(drainKey) != null) {
                cap += 1;
            }
            if (total >= cap) {
                ops.unwatch();
                return List.of("max_reached", "", "");
            }
            ops.multi();
            ops.opsForZSet().add(depKey, deployToken, (double) deadlineTs);
            execOrWatchError(ops);
            return List.of("need_deploy", "", "");
        }), WARM_ATTEMPTS);
    }

    /**
     * LUA_PLACEHOLDER equivalent: autoscale-only placeholder (same gate as ACQUIRE, does not touch
     * the idle pool).
     *
     * @param scopeId scope id
     * @param deployToken placeholder token
     * @param deadline placeholder deadline (seconds timestamp)
     * @param now current timestamp (seconds)
     * @return {@code [action]}
     */
    public List<String> placeholder(String scopeId, String deployToken, Object deadline, Object now) {
        String cfgKey = k.scopeConfig(scopeId);
        String podsKey = k.scopePods(scopeId);
        String depKey = k.scopeDeploying(scopeId);
        String drainKey = k.scopeDrainUntil(scopeId);
        long deadlineTs = intArg(deadline);

        redis.opsForZSet().removeRangeByScore(depKey, Double.NEGATIVE_INFINITY, intArg(now));

        return retry(() -> session(ops -> {
            ops.watch(List.of(cfgKey, podsKey, depKey, drainKey));
            String maxPodsRaw = hget(ops, cfgKey, "max_pods");
            if (maxPodsRaw == null) {
                ops.unwatch();
                return List.of("no_config");
            }
            long total = Util.toInt(ops.opsForZSet().zCard(podsKey)) + Util.toInt(ops.opsForZSet().zCard(depKey));
            long cap = Util.toInt(maxPodsRaw);
            if (ops.opsForValue().get(drainKey) != null) {
                cap += 1;
            }
            if (total >= cap) {
                ops.unwatch();
                return List.of("max_reached");
            }
            ops.multi();
            ops.opsForZSet().add(depKey, deployToken, (double) deadlineTs);
            execOrWatchError(ops);
            return List.of("need_deploy");
        }), WARM_ATTEMPTS);
    }

    /**
     * LUA_RELEASE equivalent: move to the idle warm pool + start the pod_ttl timer (idempotent).
     *
     * <p>The existence guard and SADD are in one transaction (WATCH pod:info: a concurrent PURGE
     * deletion triggers a retry that re-reads and returns false, so a replayed release cannot
     * resurrect an idle ghost member). The "start the timer only on the first transition" decision
     * takes the EXEC reply of SADD - SET idle_since is an independent command after the
     * transaction: putting it inside MULTI would make the replay path (SADD=0) rewrite the timer
     * too, breaking the "repeated release does not refresh idle_since" idempotency (reclaim would
     * never fire).
     *
     * <p>Known crash window (the only semantic difference from Lua): the process dies after
     * EXEC(SADD) succeeds and before SET idle_since -> an idle member without a timer that reclaim
     * skips; it self-heals through the idle_since re-timing check of rm_reconcile
     * (reconcile_once).
     *
     * @param podId pod id
     * @param scopeId scope id
     * @param now current timestamp (seconds)
     * @return {@code ["true"]} or {@code ["false"]}
     */
    public List<String> release(String podId, String scopeId, Object now) {
        String infoKey = k.podInfo(podId);
        String idleKey = k.scopeIdle(scopeId);
        long nowTs = intArg(now);

        return retry(() -> {
            Optional<List<Object>> resp = session(ops -> {
                ops.watch(infoKey);
                // The ghost guard uses HLEN for liveness (EXISTS is not executed immediately
                // before MULTI on a ClusterPipeline, see the session_manager.no_lua comments)
                if (Util.toInt(ops.opsForHash().size(infoKey)) == 0) {
                    ops.unwatch();
                    return Optional.<List<Object>>empty();
                }
                ops.multi();
                ops.opsForSet().add(idleKey, podId);
                return Optional.of(execOrWatchError(ops));
            });
            if (resp.isEmpty()) {
                return List.of("false");
            }
            List<Object> reply = resp.get();
            if (!reply.isEmpty() && Util.toInt(reply.get(0)) == 1) {
                redis.opsForValue().set(k.podIdleSince(podId), String.valueOf(nowTs));
            }
            return List.of("true");
        }, WARM_ATTEMPTS);
    }

    /**
     * LUA_DEPLOY_FOLLOWER_GATE equivalent: atomic admission into the waiting room (waiting is only
     * allowed within the limit).
     *
     * <p>Independent cleanup of expired members first (idempotent), then WATCH the single key and
     * decide before adding: re-read ZCARD and reject without adding when n+1 exceeds the limit.
     * Lua does "ZADD first, then ZCARD and back out on overflow"; under a single-key WATCH the two
     * are equivalent (a concurrent insert always triggers a WatchError re-read, so over-admission
     * is impossible).
     *
     * @param scopeId scope id
     * @param followerId follower (request) id
     * @param maxFollowers waiting room limit
     * @param deadline member deadline (seconds timestamp)
     * @param now current timestamp (seconds)
     * @return {@code ["true"]} or {@code ["false"]}
     */
    public List<String> deployFollowerGate(String scopeId, String followerId, Object maxFollowers,
                                           Object deadline, Object now) {
        String key = k.scopeDeployFollowers(scopeId);
        long limit = intArg(maxFollowers);
        long deadlineTs = intArg(deadline);
        redis.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, intArg(now));

        return retry(() -> session(ops -> {
            ops.watch(key);
            if (Util.toInt(ops.opsForZSet().zCard(key)) + 1 > limit) {
                ops.unwatch();
                return List.of("false");
            }
            ops.multi();
            ops.opsForZSet().add(key, followerId, (double) deadlineTs);
            execOrWatchError(ops);
            return List.of("true");
        }), WARM_ATTEMPTS);
    }

    // ------------------------------------------------------------------ step 4: cold path

    /**
     * LUA_REGISTER equivalent with {@code external="0"}.
     *
     * @param podId pod id
     * @param scopeId scope id
     * @param url pod SSE URL
     * @param ip pod IP
     * @param ns namespace
     * @param ver deploy version
     * @param token deploying placeholder token to clear
     * @param idleFlag "1" to put the Pod into the idle pool (hot standby)
     * @param now current timestamp (seconds)
     * @param ssePort SSE port
     * @param healthPath health path
     * @return {@code ["ok"]}
     */
    public List<String> register(String podId, String scopeId, String url, String ip, String ns, String ver,
                                 String token, String idleFlag, Object now, Object ssePort, String healthPath) {
        return register(podId, scopeId, url, ip, ns, ver, token, idleFlag, now, ssePort, healthPath, "0");
    }

    /**
     * LUA_REGISTER equivalent: deploy success registration + server-side generation stamp.
     *
     * <p>WATCH scope:config keeps the stamp atomic: when a registration races bump_generation the
     * config hash changes -> WatchError -> retry re-reads the new generation, equivalent to Lua's
     * "registration and bump queue atomically on the single Redis thread" (a Pod registered after
     * the bump naturally belongs to the new generation).
     *
     * @param podId pod id
     * @param scopeId scope id
     * @param url pod SSE URL
     * @param ip pod IP
     * @param ns namespace
     * @param ver deploy version
     * @param token deploying placeholder token to clear
     * @param idleFlag "1" to put the Pod into the idle pool (hot standby)
     * @param now current timestamp (seconds)
     * @param ssePort SSE port
     * @param healthPath health path
     * @param external "1" marks an external Pod (the purge path skips physical deletion)
     * @return {@code ["ok"]}
     */
    public List<String> register(String podId, String scopeId, String url, String ip, String ns, String ver,
                                 String token, String idleFlag, Object now, Object ssePort, String healthPath,
                                 String external) {
        String cfgKey = k.scopeConfig(scopeId);
        long nowTs = intArg(now);
        String ssePortValue = redisValue(ssePort);

        return retry(() -> session(ops -> {
            ops.watch(cfgKey);
            String genRaw = hget(ops, cfgKey, "generation");
            String gen = genRaw != null ? genRaw : "";
            String infoKey = k.podInfo(podId);
            Map<String, String> info = new LinkedHashMap<>();
            info.put("scope_id", scopeId);
            info.put("pod_sse_url", url);
            info.put("pod_ip", ip);
            info.put("namespace", ns);
            info.put("deploy_ver", ver);
            info.put("phase", "created");
            info.put("created_ts", String.valueOf(nowTs));
            info.put("sse_port", ssePortValue);
            info.put("health_path", healthPath);
            info.put("generation", gen);
            ops.multi();
            ops.opsForHash().putAll(infoKey, info);
            if ("1".equals(external)) {
                ops.opsForHash().put(infoKey, "external", "1");
            }
            ops.opsForZSet().add(k.scopePods(scopeId), podId, (double) nowTs);
            ops.opsForSet().add(k.podsAll(), podId);
            ops.opsForZSet().remove(k.scopeDeploying(scopeId), token);
            if ("1".equals(idleFlag)) {
                // Hot standby Pod: join the idle pool (invariant 5; min_idle floor protection)
                ops.opsForSet().add(k.scopeIdle(scopeId), podId);
                ops.opsForValue().set(k.podIdleSince(podId), String.valueOf(nowTs));
            }
            execOrWatchError(ops);
            return List.of("ok");
        }), COLD_ATTEMPTS);
    }

    /**
     * LUA_POP_IDLE equivalent: take a busy Pod out of the idle warm pool (idempotent pure write
     * set).
     *
     * <p>Busy accounting when a follower takes over the leader's hot standby Pod - without the pop
     * autoscale counts the busy Pod as hot standby (2026-09-17 follower_reuse leak record).
     *
     * @param podId pod id
     * @param scopeId scope id
     * @return {@code ["ok"]}
     */
    public List<String> popIdle(String podId, String scopeId) {
        session(ops -> {
            ops.multi();
            ops.opsForSet().remove(k.scopeIdle(scopeId), podId);
            ops.delete(k.podIdleSince(podId));
            return ops.exec();
        });
        return List.of("ok");
    }

    /**
     * LUA_PURGE equivalent: clear every RM key of this Pod (idempotent). Returns its scope_id.
     *
     * <p>WATCH pod:info: the scope is re-read from info inside the same transaction as the
     * deletion - a concurrent re-registration (same pod_id, different scope) triggers a WatchError
     * re-read retry, equivalent to Lua serialization, leaving no window for "leftover members in
     * the new scope's sets".
     *
     * @param podId pod id
     * @return {@code ["ok", scope_id]}
     */
    public List<String> purge(String podId) {
        String infoKey = k.podInfo(podId);

        return retry(() -> session(ops -> {
            ops.watch(infoKey);
            String scopeRaw = hget(ops, infoKey, "scope_id");
            String scope = scopeRaw != null ? scopeRaw : "";
            ops.multi();
            ops.delete(List.of(infoKey, k.podIdleSince(podId), k.podHealthFails(podId)));
            if (!scope.isEmpty()) {
                ops.opsForZSet().remove(k.scopePods(scope), podId);
                ops.opsForSet().remove(k.scopeIdle(scope), podId);
            }
            ops.opsForSet().remove(k.podsAll(), podId);
            execOrWatchError(ops);
            return List.of("ok", scope);
        }), COLD_ATTEMPTS);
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

    /** HGET as a String ({@code null} when the field or key does not exist). */
    private static String hget(RedisOperations<String, String> ops, String key, String field) {
        Object value = ops.opsForHash().get(key, field);
        String result = value == null ? null : str(value);
        return result;
    }

    /** EXEC; an aborted transaction (watched key changed) is raised as {@link WatchError}. */
    private static List<Object> execOrWatchError(RedisOperations<String, String> ops) {
        List<Object> resp = ops.exec();
        if (RedisCompat.execAborted(resp)) {
            throw new WatchError("Watched variable changed.");
        }
        return resp;
    }

    /** Python {@code s(x)}: Redis reply to String ("" for None). */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * Encodes a Redis HSET value like redis-py: numbers and strings as their text; {@code None} is
     * rejected (redis-py raises DataError).
     */
    private static String redisValue(Object value) {
        if (value == null) {
            throw new IllegalArgumentException(
                "Invalid input of type: 'NoneType'. Convert to a bytes, string, int or float first.");
        }
        return String.valueOf(value);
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
     * Port of agent_runtime/resource_manager/no_lua.py ({@code _HANDLERS}): Lua source to handler
     * dispatch table, built on first use.
     */
    private static final class Handlers {
        static final Map<String, BiFunction<ResourceNoLua, Object[], List<String>>> BY_SCRIPT;

        static {
            Map<String, BiFunction<ResourceNoLua, Object[], List<String>>> byScript = new HashMap<>();
            byScript.put(LuaScripts.LUA_ACQUIRE, (self, a) -> {
                requireArgs(a, 5);
                return self.acquire(strArg(a, 0), strArg(a, 1), strArg(a, 2), a[3], a[4]);
            });
            byScript.put(LuaScripts.LUA_PLACEHOLDER, (self, a) -> {
                requireArgs(a, 4);
                return self.placeholder(strArg(a, 0), strArg(a, 1), a[2], a[3]);
            });
            byScript.put(LuaScripts.LUA_REGISTER, (self, a) -> {
                requireArgs(a, 11);
                if (a.length > 11) {
                    return self.register(strArg(a, 0), strArg(a, 1), strArg(a, 2), strArg(a, 3), strArg(a, 4),
                        strArg(a, 5), strArg(a, 6), strArg(a, 7), a[8], a[9], strArg(a, 10), strArg(a, 11));
                }
                return self.register(strArg(a, 0), strArg(a, 1), strArg(a, 2), strArg(a, 3), strArg(a, 4),
                    strArg(a, 5), strArg(a, 6), strArg(a, 7), a[8], a[9], strArg(a, 10));
            });
            byScript.put(LuaScripts.LUA_RELEASE, (self, a) -> {
                requireArgs(a, 3);
                return self.release(strArg(a, 0), strArg(a, 1), a[2]);
            });
            byScript.put(LuaScripts.LUA_POP_IDLE, (self, a) -> self.popIdle(strArg(a, 0), strArg(a, 1)));
            byScript.put(LuaScripts.LUA_PURGE, (self, a) -> self.purge(strArg(a, 0)));
            byScript.put(LuaScripts.LUA_DEPLOY_FOLLOWER_GATE, (self, a) -> {
                requireArgs(a, 5);
                return self.deployFollowerGate(strArg(a, 0), strArg(a, 1), a[2], a[3], a[4]);
            });
            BY_SCRIPT = Collections.unmodifiableMap(byScript);
        }

        private Handlers() {
        }
    }
}
