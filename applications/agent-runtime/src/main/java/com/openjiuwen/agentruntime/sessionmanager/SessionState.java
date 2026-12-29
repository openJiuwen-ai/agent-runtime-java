/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.Config;
import com.openjiuwen.agentruntime.RedisLuaMode;
import com.openjiuwen.runtime.service.context.RedisCompat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/session_manager/state.py (class SessionState).
 *
 * <p>Read/write facade of the SM runtime state: holds the redis client + the Lua scripts; every SM
 * component accesses Redis through it. Business components (orchestrator / sweeper / facade /
 * config_store) do not build key names and do not eval Lua directly -- everything goes through the
 * methods of this class, so the key schema and the script calls live in one place.
 *
 * @since 2026-12-18
 */
@Component
public class SessionState {
    private static final Logger LOG = LoggerFactory.getLogger(SessionState.class);

    /** Owner-checked release (GET == token then DEL). */
    private static final RedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('GET', KEYS[1]) == ARGV[1] then "
            + "return redis.call('DEL', KEYS[1]) else return 0 end",
        Long.class);

    /** Owner-checked watchdog renewal (GET == token then EXPIRE). */
    private static final RedisScript<Long> REFRESH_LOCK_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('GET', KEYS[1]) == ARGV[1] then "
            + "return redis.call('EXPIRE', KEYS[1], ARGV[2]) else return 0 end",
        Long.class);

    /** Default session TTL used by rebind/touch when the session HASH has no session_ttl. */
    private static final int DEFAULT_TTL = 60;

    /** Default upper bound of one expiry pass. */
    private static final int DEFAULT_DUE_LIMIT = 1000;

    private final StringRedisTemplate redis;

    private final SMKeys k;

    private final SessionNoLua noLua;

    /** Compiled script handles by Lua source (Spring caches the SHA and uses EVALSHA with EVAL fallback). */
    private final Map<String, RedisScript<List<Object>>> scripts = new ConcurrentHashMap<>();

    /**
     * {@code null} until the first eval: then the process-level default is read and frozen. Guarded
     * by being written idempotently (every thread resolves the same value).
     */
    private volatile Boolean useLua;

    /**
     * Spring constructor: keys use the default prefix {@code sm_key_prefix()} of the application
     * config and the Lua mode is resolved lazily from the process-level default.
     *
     * @param redis string redis template
     * @param config application config providing the SM key prefix
     */
    @Autowired
    public SessionState(StringRedisTemplate redis, Config config) {
        this(redis, new SMKeys(config.smKeyPrefix()), null);
    }

    /**
     * Creates the state facade with explicit keys and a lazily resolved Lua mode.
     *
     * @param redis string redis template
     * @param keys key builder
     */
    public SessionState(StringRedisTemplate redis, SMKeys keys) {
        this(redis, keys, null);
    }

    /**
     * Creates the state facade.
     *
     * @param redis string redis template
     * @param keys key builder
     * @param useLua {@code null} means: on the first eval read the process-level default (set by
     *               {@code main.start()} from AGENT_RUNTIME_REDIS_LUA) and freeze it; an unset default
     *               means lua (existing behaviour, zero impact outside EVAL-disabled environments)
     */
    public SessionState(StringRedisTemplate redis, SMKeys keys, Boolean useLua) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.k = Objects.requireNonNull(keys, "keys");
        this.useLua = useLua;
        this.noLua = new SessionNoLua(this.redis, this.k);
    }

    /**
     * The redis client.
     *
     * @return the template
     */
    public StringRedisTemplate redis() {
        return redis;
    }

    /**
     * The key builder.
     *
     * @return the keys
     */
    public SMKeys k() {
        return k;
    }

    /**
     * Key prefix (with the trailing colon): KEYS[1]/ARGV[1] of eval, the EVAL routing anchor under
     * Redis Cluster.
     *
     * @return the prefix with trailing colon
     */
    public String prefix() {
        return k.prefix() + ":";
    }

    /**
     * Mode resolution (lazily frozen): explicit argument &gt; process-level default &gt; lua.
     */
    boolean luaEnabled() {
        Boolean current = useLua;
        if (current == null) {
            current = resolveProcessDefault();
            useLua = current;
        }
        return current;
    }

    /**
     * Reads {@code redis_lua_mode.get_default()}; an unset default means lua. The value is read as
     * {@code Object} so both an {@code Optional<Boolean>} and a nullable {@code Boolean} default are
     * accepted.
     */
    private static boolean resolveProcessDefault() {
        Object value = RedisLuaMode.getDefault();
        if (value instanceof Optional<?> optional) {
            value = optional.orElse(null);
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        return true;
    }

    /**
     * Single EVAL exit: automatically passes the key prefix and converts every returned element to
     * a string.
     *
     * <p>In no-Lua mode ({@code useLua=false} / process-level off) it dispatches to the
     * WATCH/MULTI/EXEC equivalent in {@link SessionNoLua} -- same arguments, same flat return
     * convention; the post-processing here (slow probe / anomaly trace) is shared by both branches.
     *
     * <p>Error policy (avoid log flooding): every SM Lua normally returns a non-empty table, so
     * nil/false is a real anomaly and logs WARNING (the scope_full fallback of route_place would
     * otherwise hide it, so it is traced separately here); a single call over
     * {@link State#SLOW_EVAL_MS} logs WARNING (Redis latency probe); a normal eval logs DEBUG only.
     *
     * @param script Lua source (one of the {@link LuaScripts} constants)
     * @param args script arguments after the prefix (ARGV[2..])
     * @return the flat string result, empty on an anomaly
     */
    public List<String> eval(String script, Object... args) {
        long t0 = System.nanoTime();
        Object result;
        if (luaEnabled()) {
            // KEYS[1] declares the prefix: a cluster client routes the EVAL to the node owning the
            // hash tag (numkeys=0 is routed randomly, and a script touching a non-local key fails
            // with "non local key", reproduced 20/30 in a real environment); the script body still
            // reads ARGV[1]. On a single instance an extra declared but unused KEYS has no effect.
            Object[] argv = new Object[args.length + 1];
            argv[0] = prefix();
            for (int i = 0; i < args.length; i++) {
                argv[i + 1] = String.valueOf(args[i]);
            }
            result = redis.execute(redisScript(script), List.of(prefix()), argv);
        } else {
            result = noLua.dispatch(script, args);
        }
        double durationMs = (System.nanoTime() - t0) / 1_000_000.0;
        String arg0 = args.length > 0 ? String.valueOf(args[0]) : "-";
        if (durationMs > State.SLOW_EVAL_MS) {
            LOG.warn("lua eval slow: script={} duration_ms={} arg0={}",
                State.scriptTag(script), String.format(Locale.ROOT, "%.1f", durationMs), arg0);
        }
        if (result == null || Boolean.FALSE.equals(result)) {
            LOG.warn("lua returned empty (anomaly): script={} arg0={}", State.scriptTag(script), arg0);
            return Collections.emptyList();
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("lua eval: script={} duration_ms={} argc={}", State.scriptTag(script),
                String.format(Locale.ROOT, "%.1f", durationMs), args.length);
        }
        if (result instanceof Collection<?> items) {
            List<String> out = new ArrayList<>(items.size());
            for (Object item : items) {
                out.add(s(item));
            }
            return out;
        }
        return List.of(s(result));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private RedisScript<List<Object>> redisScript(String script) {
        return scripts.computeIfAbsent(script,
            src -> (RedisScript<List<Object>>) (RedisScript) new DefaultRedisScript<>(src, List.class));
    }

    // -------------------------------------------------------------- route core

    /**
     * Returns (action, pod_id); action is one of refresh/placed/scope_full/need_acquire/rebind.
     *
     * <p>rebind: the binding has been reclaimed lazily (expired / Pod registration gone); the caller
     * must retry with a first-fit result (no placement happens in this call, see the
     * {@link LuaScripts} notes).
     *
     * <p>An empty/anomalous return falls back to "scope_full" (fail-closed, traced as WARNING by the
     * eval layer) -- after the scenario F fast failure this fallback surfaces as an immediate 503
     * SCOPE_FULL.
     *
     * @param sessionId session id
     * @param scopeId scope id
     * @param expiryTs new expiry timestamp
     * @param sessionTtl session ttl in seconds
     * @param scopeConcurrency scope concurrency gate
     * @param podConcurrency pod concurrency gate
     * @param maxPods max pods of the scope
     * @param now current timestamp in seconds
     * @return the action and pod id
     */
    public RoutePlaceResult routePlace(String sessionId, String scopeId, long expiryTs, long sessionTtl,
        long scopeConcurrency, long podConcurrency, long maxPods, long now) {
        List<String> ret = eval(LuaScripts.LUA_ROUTE_PLACE,
            sessionId, scopeId, expiryTs, sessionTtl, scopeConcurrency, podConcurrency, maxPods, now);
        return new RoutePlaceResult(ret.isEmpty() ? "scope_full" : ret.get(0), ret.size() > 1 ? ret.get(1) : "");
    }

    /**
     * Removes a session (idempotent).
     *
     * @param sessionId session id
     * @return {'scope_id','pod_id','remaining'}, or empty when it did not exist
     */
    public Optional<Map<String, String>> evict(String sessionId) {
        List<String> ret = eval(LuaScripts.LUA_EVICT, sessionId);
        if (ret.isEmpty() || "noop".equals(ret.get(0))) {
            return Optional.empty();
        }
        if ("rubble".equals(ret.get(0))) {
            // The rubble cleaned itself up (half-written hash lacking scope/pod) -- trace it so the
            // external source editing the key directly can be located.
            LOG.warn("evict rubble session (hash missing scope/pod): session={}", sessionId);
            return Optional.empty();
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("scope_id", ret.get(1));
        out.put("pod_id", ret.get(2));
        out.put("remaining", ret.get(3));
        return Optional.of(out);
    }

    /**
     * Rebinds with the default TTL of 60 seconds.
     *
     * @param fromSessionId temporary route key
     * @param toSessionId real session id, empty string = evict
     * @param now current timestamp in seconds
     * @return see {@link #rebind(String, String, long, long)}
     */
    public Map<String, String> rebind(String fromSessionId, String toSessionId, long now) {
        return rebind(fromSessionId, toSessionId, now, DEFAULT_TTL);
    }

    /**
     * Atomic rebind of a temporary route key (real id backfill of session.create, idempotent).
     *
     * <p>{@code toSessionId} empty string = evict (create failed, release the slot immediately).
     * Returns {@code {'action','scope_id','pod_id','remaining'}}; the action values are described on
     * {@link LuaScripts#LUA_REBIND} (noop/rubble/evicted/overtaken/rebound).
     *
     * @param fromSessionId temporary route key
     * @param toSessionId real session id, empty string = evict
     * @param now current timestamp in seconds
     * @param defaultTtl TTL used when the binding has no session_ttl
     * @return the action map
     */
    public Map<String, String> rebind(String fromSessionId, String toSessionId, long now, long defaultTtl) {
        List<String> ret = eval(LuaScripts.LUA_REBIND, fromSessionId, toSessionId, now, defaultTtl);
        Map<String, String> out = new LinkedHashMap<>();
        if (ret.isEmpty()) {
            // Fallback for an empty return of the eval layer (the real anomaly is already traced as
            // WARNING) -- same fail-closed stance as route_place: treat from as absent, the caller
            // has no side effect to perform.
            out.put("action", "noop");
            out.put("scope_id", "");
            out.put("pod_id", "");
            out.put("remaining", "0");
            return out;
        }
        if ("rubble".equals(ret.get(0))) {
            LOG.warn("rebind rubble session (hash missing scope/pod): from={}", fromSessionId);
        }
        out.put("action", ret.get(0));
        out.put("scope_id", ret.size() > 1 ? ret.get(1) : "");
        out.put("pod_id", ret.size() > 2 ? ret.get(2) : "");
        out.put("remaining", ret.size() > 3 ? ret.get(3) : "0");
        return out;
    }

    /**
     * Keep-alive with the default TTL of 60 seconds.
     *
     * @param sessionId session id
     * @param now current timestamp in seconds
     * @return (touched, pod_id)
     */
    public TouchResult touch(String sessionId, long now) {
        return touch(sessionId, now, DEFAULT_TTL);
    }

    /**
     * Keep-alive. Returns (touched, pod_id).
     *
     * @param sessionId session id
     * @param now current timestamp in seconds
     * @param defaultTtl TTL used when the session HASH has no session_ttl
     * @return (touched, pod_id)
     */
    public TouchResult touch(String sessionId, long now, long defaultTtl) {
        List<String> ret = eval(LuaScripts.LUA_TOUCH, sessionId, now, defaultTtl);
        return new TouchResult(!ret.isEmpty() && "true".equals(ret.get(0)), ret.size() > 1 ? ret.get(1) : "");
    }

    // -------------------------------------------------------------- Pod registration

    /**
     * After a successful acquire, registers the new Pod in the candidate set of this scope (three
     * registrations + admission order).
     *
     * @param scopeId scope id
     * @param podId pod id
     * @param sseUrl SSE url of the Pod
     * @param deployVer deploy version
     */
    public void registerPod(String scopeId, String podId, String sseUrl, String deployVer) {
        eval(LuaScripts.LUA_REGISTER_POD, scopeId, podId, sseUrl, deployVer);
    }

    /**
     * On notify_pod_dead clears all SM registrations of the (scope, pod) (idempotent).
     *
     * @param scopeId scope id
     * @param podId pod id
     */
    public void cleanupPod(String scopeId, String podId) {
        eval(LuaScripts.LUA_CLEANUP_POD, scopeId, podId);
    }

    /**
     * Reads the SSE address of the Pod (returned by route for the gateway's direct connection).
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return the url, empty when absent
     */
    public String podSseUrl(String scopeId, String podId) {
        return s(redis.opsForHash().get(k.podInfo(scopeId, podId), "sse_url"));
    }

    /**
     * Reads the deploy version of the Pod.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return the version, empty when absent
     */
    public String podDeployVer(String scopeId, String podId) {
        return s(redis.opsForHash().get(k.podInfo(scopeId, podId), "deploy_ver"));
    }

    /**
     * Members of the scope candidate set (admission order).
     *
     * @param scopeId scope id
     * @return pod ids
     */
    public List<String> scopePodIds(String scopeId) {
        Set<String> members = redis.opsForZSet().range(k.scopePods(scopeId), 0, -1);
        return members == null ? new ArrayList<>() : new ArrayList<>(members);
    }

    /**
     * Every "{scope_id}:{pod_id}" (enumerated by the sweeper empty-Pod pass), sorted.
     *
     * @return sorted entries
     */
    public List<String> registeredPods() {
        return sortedMembers(k.podsRegistered());
    }

    /**
     * Reverse lookup: which scopes reference the Pod (used by notify_pod_dead), sorted.
     *
     * @param podId pod id
     * @return sorted scope ids
     */
    public List<String> podScopes(String podId) {
        return sortedMembers(k.podScopes(podId));
    }

    /**
     * Session ids on the (scope, Pod), sorted.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return sorted session ids
     */
    public List<String> podSessionIds(String scopeId, String podId) {
        return sortedMembers(k.podSessions(scopeId, podId));
    }

    private List<String> sortedMembers(String key) {
        Set<String> members = redis.opsForSet().members(key);
        List<String> out = new ArrayList<>();
        if (members != null) {
            for (String member : members) {
                out.add(s(member));
            }
        }
        Collections.sort(out);
        return out;
    }

    // -------------------------------------------------------------- sweeper

    /**
     * Atomic decision of the empty-Pod pass: only when notified is true does the caller fire
     * idle_consider.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return whether the Pod was marked as notified
     */
    public boolean sweepIdleNotify(String scopeId, String podId) {
        List<String> ret = eval(LuaScripts.LUA_SWEEP_IDLE_NOTIFY, scopeId, podId);
        return !ret.isEmpty() && "true".equals(ret.get(0));
    }

    /**
     * Expiry pass with the default limit of 1000.
     *
     * @param now current timestamp in seconds
     * @return expired session ids
     */
    public List<String> dueSessionIds(long now) {
        return dueSessionIds(now, DEFAULT_DUE_LIMIT);
    }

    /**
     * Expiry pass: sessions of the global expiry set that have expired (at most {@code limit}).
     *
     * @param now current timestamp in seconds
     * @param limit maximum number returned
     * @return expired session ids, in score order
     */
    public List<String> dueSessionIds(long now, int limit) {
        Set<String> members = redis.opsForZSet().rangeByScore(k.sessionExpiry(), Double.NEGATIVE_INFINITY, now);
        List<String> out = new ArrayList<>();
        if (members == null) {
            return out;
        }
        for (String member : members) {
            if (out.size() >= limit) {
                break;
            }
            out.add(s(member));
        }
        return out;
    }

    /**
     * SET NX EX lock acquisition (tick-level leader election / config_sync serialization).
     *
     * @param key lock key
     * @param ttl lock TTL in seconds
     * @param token owner token
     * @return whether the lock was acquired
     */
    public boolean tryLock(String key, long ttl, String token) {
        Boolean ok = redis.opsForValue().setIfAbsent(key, token, Duration.ofSeconds(ttl));
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Releases the lock (owner only, never deletes someone else's lock).
     *
     * <p>Lua mode runs an atomic EVAL script; no-Lua mode ({@code useLua=false} / process-level off)
     * uses the {@code redis_compat.watch_cas} equivalent (DEL only when GET == token).
     *
     * @param key lock key
     * @param token owner token
     */
    public void unlock(String key, String token) {
        if (luaEnabled()) {
            redis.execute(UNLOCK_SCRIPT, List.of(key), token);
            return;
        }
        RedisCompat.watchCas(redis, key, token, ops -> ops.delete(key));
    }

    /**
     * Watchdog renewal (owner only, never renews someone else's lock); returns whether the lock is
     * still held.
     *
     * <p>Introduces no new key (EXPIRE on the existing lock key), so the Redis Cluster same-slot
     * discipline is unaffected.
     *
     * @param key lock key
     * @param ttl new TTL in seconds
     * @param token owner token
     * @return whether still held
     */
    public boolean refreshLock(String key, long ttl, String token) {
        if (luaEnabled()) {
            Long ok = redis.execute(REFRESH_LOCK_SCRIPT, List.of(key), token, String.valueOf(ttl));
            return ok != null && ok != 0L;
        }
        return RedisCompat.watchCas(redis, key, token, ops -> ops.expire(key, Duration.ofSeconds(ttl)))
            .isPresent();
    }

    // -------------------------------------------------------------- diagnostic read-only (/visualization/*)

    /**
     * Single session HASH (scope_id/pod_id/expiry/session_ttl).
     *
     * @param sessionId session id
     * @return the hash fields, empty when absent
     */
    public Map<String, String> sessionHash(String sessionId) {
        Map<Object, Object> raw = redis.opsForHash().entries(k.session(sessionId));
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> entry : raw.entrySet()) {
            out.put(s(entry.getKey()), s(entry.getValue()));
        }
        return out;
    }

    /**
     * Score of the session in the global expiry ZSET (expiry timestamp; empty when absent).
     *
     * @param sessionId session id
     * @return the score
     */
    public Optional<Double> sessionExpiryScore(String sessionId) {
        return Optional.ofNullable(redis.opsForZSet().score(k.sessionExpiry(), sessionId));
    }

    /**
     * Number of active sessions of the scope.
     *
     * @param scopeId scope id
     * @return SCARD of scope:sessions (0 when unavailable)
     */
    public int scopeSessionCount(String scopeId) {
        Long size = redis.opsForSet().size(k.scopeSessions(scopeId));
        return size == null ? 0 : size.intValue();
    }

    // -------------------------------------------------------------- routing snapshot

    /**
     * Reads the raw snapshot JSON (empty string = no snapshot; the caller rebuilds from the DB).
     *
     * @return the JSON text or empty
     */
    public String routingSnapshotRaw() {
        return s(redis.opsForValue().get(k.routingSnapshot()));
    }

    /**
     * Atomic SET overwrite of the snapshot (the only write point of config_sync / the rebuild path).
     *
     * @param text snapshot JSON
     */
    public void writeRoutingSnapshot(String text) {
        redis.opsForValue().set(k.routingSnapshot(), text);
    }

    /** Redis value to string ({@code util.s}: null becomes the empty string). */
    private static String s(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return value.toString();
    }

    /**
     * Result of {@link #routePlace}: the Python tuple {@code (action, pod_id)}.
     *
     * @param action refresh / placed / scope_full / need_acquire / rebind
     * @param podId chosen or bound pod id, empty when none
     */
    public record RoutePlaceResult(String action, String podId) {
    }

    /**
     * Result of {@link #touch}: the Python tuple {@code (touched, pod_id)}.
     *
     * @param touched whether the session was extended
     * @param podId bound pod id, empty when not touched
     */
    public record TouchResult(boolean touched, String podId) {
    }
}
