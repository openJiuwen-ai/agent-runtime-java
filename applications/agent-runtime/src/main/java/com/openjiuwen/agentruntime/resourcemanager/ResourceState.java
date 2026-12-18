/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.openjiuwen.agentruntime.Config;
import com.openjiuwen.agentruntime.RedisLuaMode;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.runtime.service.context.RedisCompat;

/**
 * Port of agent_runtime/resource_manager/state.py.
 *
 * <p>Read/write facade of the RM runtime state: the key schema ({@link RMKeys}) plus the only exit of Lua
 * calls. Module-level constants of state.py and {@code _script_tag} live in {@link State}.
 *
 * <p>Key schema (HLD section 5.2 / RM design section 3): prefix {@code {resource_manager}:}, business keys
 * carry an extra {@code resource:} segment. Every count is derived from a SET/ZSET (SCARD/ZCARD), with no
 * standalone counters. The braces make the prefix a Redis Cluster hash tag, so all RM keys share a slot.
 */
@Component
public class ResourceState {
    private static final Logger LOG = LoggerFactory.getLogger(ResourceState.class);

    /** Same as {@link State#DEPLOY_TOKEN_TTL} (kept here for callers that use the class constant). */
    public static final int DEPLOY_TOKEN_TTL = State.DEPLOY_TOKEN_TTL;

    /** Owner-checked unlock script (same text as Python's inline EVAL). */
    private static final String UNLOCK_LUA =
        "if redis.call('GET', KEYS[1]) == ARGV[1] then "
            + "return redis.call('DEL', KEYS[1]) else return 0 end";

    private static final RedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(UNLOCK_LUA, Long.class);

    /** Script text -> Spring script wrapper (keeps the SHA1 so EVALSHA can be reused). */
    @SuppressWarnings("rawtypes")
    private static final Map<String, RedisScript<List>> SCRIPTS = new ConcurrentHashMap<>();

    /** Redis client (public for parity with Python's {@code state.redis} used by the orchestrator). */
    public final StringRedisTemplate redis;

    /** Key builder (public for parity with Python's {@code state.k}). */
    public final RMKeys k;

    private final Clock clock;

    private final ResourceNoLua noLua;

    /** {@code null} = resolve lazily from the process-level default on first eval and then pin it. */
    private volatile Boolean useLua;

    /**
     * Spring constructor: keys from {@code config.rm_key_prefix()}, Lua mode resolved lazily from the
     * process-level default (same as {@code ResourceState(redis)} in Python).
     *
     * @param redis Redis client
     * @param config application config (provides the RM key prefix)
     */
    @Autowired
    public ResourceState(StringRedisTemplate redis, Config config) {
        this(redis, new RMKeys(config.rmKeyPrefix()), null, Clock.systemUTC());
    }

    /**
     * Creates the state facade with explicit keys and mode.
     *
     * @param redis Redis client
     * @param keys key builder
     * @param useLua explicit mode, {@code null} = process-level default (lua when unset)
     */
    public ResourceState(StringRedisTemplate redis, RMKeys keys, Boolean useLua) {
        this(redis, keys, useLua, Clock.systemUTC());
    }

    /**
     * Creates the state facade with explicit keys, mode and clock.
     *
     * @param redis Redis client
     * @param keys key builder
     * @param useLua explicit mode, {@code null} = process-level default (lua when unset)
     * @param clock clock for {@code now_ts()}
     */
    public ResourceState(StringRedisTemplate redis, RMKeys keys, Boolean useLua, Clock clock) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.k = Objects.requireNonNull(keys, "keys");
        this.useLua = useLua;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.noLua = new ResourceNoLua(this.redis, this.k);
    }

    /**
     * Redis client accessor.
     *
     * @return the client
     */
    public StringRedisTemplate redis() {
        return redis;
    }

    /**
     * Key builder accessor.
     *
     * @return the keys
     */
    public RMKeys k() {
        return k;
    }

    /**
     * Key prefix including the trailing colon ({@code {resource_manager}:}).
     *
     * @return prefix with colon
     */
    public String prefix() {
        return k.prefix + ":";
    }

    /**
     * Lua source -> constant name (diagnostics), see {@link State#scriptTag(String)}.
     *
     * @param script Lua source
     * @return constant name or md5 prefix
     */
    public static String scriptTag(String script) {
        return State.scriptTag(script);
    }

    /** Mode resolution (lazily pinned): explicit argument > process-level default > lua. */
    private boolean luaEnabled() {
        Boolean mode = useLua;
        if (mode == null) {
            Boolean def = processDefault();
            mode = def == null ? Boolean.TRUE : def;
            useLua = mode;
        }
        return mode;
    }

    /** Reads {@code redis_lua_mode.get_default()} ({@code null} = unset). */
    private static Boolean processDefault() {
        return RedisLuaMode.getDefault().orElse(null);
    }

    private long nowTs() {
        return clock.instant().getEpochSecond();
    }

    /**
     * Unified EVAL exit (anomalies are logged, same policy as session_manager.state.eval).
     *
     * <p>In no-Lua mode this dispatches to the WATCH/MULTI/EXEC equivalent of {@link ResourceNoLua} --
     * same arguments, same flat return convention.
     *
     * <p>Every RM Lua normally returns a non-empty table; nil is a real anomaly -> WARNING (the no_config
     * fallback of acquire would hide it); a single run over {@link State#SLOW_EVAL_MS} -> WARNING; otherwise
     * DEBUG only.
     *
     * @param script Lua source (one of {@link LuaScripts})
     * @param args arguments after the prefix (ARGV[2..])
     * @return flat list of strings, empty on anomaly
     */
    @SuppressWarnings("rawtypes")
    public List<String> eval(String script, Object... args) {
        long t0 = System.nanoTime();
        List<?> result;
        if (luaEnabled()) {
            // KEYS[1] declares the prefix as routing anchor (cluster routes to the node owning the
            // tag); the script body still reads ARGV[1] -- same measured conclusion as
            // session_manager.state.eval
            Object[] argv = new Object[args.length + 1];
            argv[0] = prefix();
            for (int i = 0; i < args.length; i++) {
                argv[i + 1] = argString(args[i]);
            }
            RedisScript<List> redisScript = SCRIPTS.computeIfAbsent(script, src -> RedisScript.of(src, List.class));
            result = redis.execute(redisScript, List.of(prefix()), argv);
        } else {
            result = noLua.dispatch(script, args);
        }
        double durationMs = (System.nanoTime() - t0) / 1_000_000.0;
        String arg0 = args.length > 0 ? String.valueOf(args[0]) : "-";
        if (durationMs > State.SLOW_EVAL_MS) {
            LOG.warn("lua eval slow: script={} duration_ms={} arg0={}",
                scriptTag(script), String.format("%.1f", durationMs), arg0);
        }
        if (result == null) {
            LOG.warn("lua returned empty (anomaly): script={} arg0={}", scriptTag(script), arg0);
            return new ArrayList<>();
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("lua eval: script={} duration_ms={} argc={}",
                scriptTag(script), String.format("%.1f", durationMs), args.length);
        }
        List<String> out = new ArrayList<>(result.size());
        for (Object item : result) {
            out.add(s(item));
        }
        return out;
    }

    // -------------------------------------------------------------- acquire path

    /**
     * LUA_ACQUIRE: returns (action, pod_id, pod_sse_url) as a 3-element list.
     *
     * <p>action is one of reuse (warm Pod taken) / need_deploy (placeholder placed) / max_reached /
     * no_config. Placeholder deadline = now + DEPLOY_TOKEN_TTL (aligned with the deploy lock window; crash
     * leftovers are cleared by the next gate's ZREMRANGEBYSCORE).
     *
     * @param scopeId scope id
     * @param deployVer wanted deploy version
     * @param deployToken placeholder token
     * @return [action, pod_id, pod_sse_url]
     */
    public List<String> acquire(String scopeId, String deployVer, String deployToken) {
        long now = nowTs();
        List<String> ret = eval(LuaScripts.LUA_ACQUIRE, scopeId, deployVer, deployToken,
            now + DEPLOY_TOKEN_TTL, now);
        return List.of(
            !ret.isEmpty() ? ret.get(0) : "no_config",
            ret.size() > 1 ? ret.get(1) : "",
            ret.size() > 2 ? ret.get(2) : "");
    }

    /**
     * LUA_REGISTER with the keyword defaults ({@code sse_port=None, health_path="", external=False}).
     *
     * @param podId Pod id
     * @param scopeId scope id
     * @param podSseUrl SSE URL of the Pod
     * @param podIp Pod IP
     * @param namespace namespace
     * @param deployVer deploy version
     * @param deployToken placeholder token to clear
     * @param idleFlag true = hot standby, enters the idle pool
     * @param now registration timestamp (seconds)
     */
    public void registerPod(String podId, String scopeId, String podSseUrl, String podIp, String namespace,
                            String deployVer, String deployToken, boolean idleFlag, long now) {
        registerPod(podId, scopeId, podSseUrl, podIp, namespace, deployVer, deployToken, idleFlag, now,
            null, "", false);
    }

    /**
     * LUA_REGISTER: registration after a successful deploy (clears the deploying placeholder;
     * idleFlag=hot standby enters the idle pool).
     *
     * <p>sse_port/health_path are baked into info -- health probing uses the Pod's own contract parameters
     * (after a class-A change the scope's current config has moved on; new parameters must not be used to
     * probe old Pods). external=true: an externally pre-built Pod of the routing supply mode (info stores
     * external=1, purge skips the physical delete / watch skips the K8s phase check); deploy_token may be
     * an empty string (ZREM of a missing member is a no-op).
     *
     * @param podId Pod id
     * @param scopeId scope id
     * @param podSseUrl SSE URL of the Pod
     * @param podIp Pod IP
     * @param namespace namespace
     * @param deployVer deploy version
     * @param deployToken placeholder token to clear
     * @param idleFlag true = hot standby, enters the idle pool
     * @param now registration timestamp (seconds)
     * @param ssePort SSE port baked into info ({@code null}/0 = empty)
     * @param healthPath health path baked into info
     * @param external true for an external (routing mode) Pod
     */
    public void registerPod(String podId, String scopeId, String podSseUrl, String podIp, String namespace,
                            String deployVer, String deployToken, boolean idleFlag, long now,
                            Integer ssePort, String healthPath, boolean external) {
        eval(LuaScripts.LUA_REGISTER, podId, scopeId, podSseUrl, podIp, namespace, deployVer, deployToken,
            idleFlag ? "1" : "0", now,
            ssePort != null && ssePort != 0 ? String.valueOf(ssePort) : "",
            healthPath == null ? "" : healthPath,
            external ? "1" : "0");
    }

    /**
     * LUA_RELEASE (idle_consider): move into the idle warm pool and start the pod_ttl timer. Idempotent.
     *
     * @param podId Pod id
     * @param scopeId scope id
     * @param now timestamp (seconds)
     * @return true when the Pod is (now) in the idle pool
     */
    public boolean release(String podId, String scopeId, long now) {
        List<String> ret = eval(LuaScripts.LUA_RELEASE, podId, scopeId, now);
        return !ret.isEmpty() && "true".equals(ret.get(0));
    }

    /**
     * LUA_POP_IDLE: busy occupation pops the Pod out of the idle warm pool + clears idle_since. Idempotent.
     *
     * <p>Used when a follower takes over the leader's hot-standby Pod -- aligned with the bookkeeping of the
     * reuse branch of LUA_ACQUIRE (the inverse of release: clears the timer instead of starting it).
     *
     * @param podId Pod id
     * @param scopeId scope id
     */
    public void popIdle(String podId, String scopeId) {
        eval(LuaScripts.LUA_POP_IDLE, podId, scopeId);
    }

    /**
     * LUA_PURGE: clears every RM key of the Pod. Returns its scope_id (empty = did not exist).
     *
     * @param podId Pod id
     * @return scope id or empty string
     */
    public String purge(String podId) {
        List<String> ret = eval(LuaScripts.LUA_PURGE, podId);
        return ret.size() > 1 ? ret.get(1) : "";
    }

    /**
     * LUA_PLACEHOLDER: autoscale-only placeholder (never touches the idle pool; deadline same as acquire).
     *
     * @param scopeId scope id
     * @param deployToken placeholder token
     * @return need_deploy / max_reached / no_config
     */
    public String deployPlaceholder(String scopeId, String deployToken) {
        long now = nowTs();
        List<String> ret = eval(LuaScripts.LUA_PLACEHOLDER, scopeId, deployToken, now + DEPLOY_TOKEN_TTL, now);
        return !ret.isEmpty() ? ret.get(0) : "no_config";
    }

    /**
     * Clears the placeholder when a deploy fails / is abandoned (error paths must clear it, otherwise
     * max_pods stays inflated forever).
     *
     * @param scopeId scope id
     * @param token placeholder token
     */
    public void clearDeployToken(String scopeId, String token) {
        redis.opsForZSet().remove(k.scopeDeploying(scopeId), token);
    }

    /**
     * Clears expired deploying placeholders (score &lt;= now): crash leftover self-healing, returns the
     * number cleared.
     *
     * @param scopeId scope id
     * @return number of removed placeholders
     */
    public int reapExpiredDeploying(String scopeId) {
        return toInt(redis.opsForZSet().removeRangeByScore(
            k.scopeDeploying(scopeId), Double.NEGATIVE_INFINITY, nowTs()));
    }

    // -------------------------------------------------------------- follower waiting room

    /**
     * LUA_DEPLOY_FOLLOWER_GATE: atomic admission (clear expired -> ZADD -> self-withdraw over the limit).
     *
     * @param scopeId scope id
     * @param followerId follower id (request id)
     * @param maxFollowers admission limit
     * @param deadline member deadline (seconds)
     * @param now timestamp (seconds)
     * @return true when admitted
     */
    public boolean tryAddDeployFollower(String scopeId, String followerId, int maxFollowers,
                                        long deadline, long now) {
        List<String> ret = eval(LuaScripts.LUA_DEPLOY_FOLLOWER_GATE, scopeId, followerId, maxFollowers,
            deadline, now);
        return !ret.isEmpty() && "true".equals(ret.get(0));
    }

    /**
     * The follower leaves the waiting room (error paths must clear it, otherwise a pc-1 slot stays taken).
     *
     * @param scopeId scope id
     * @param followerId follower id
     */
    public void removeDeployFollower(String scopeId, String followerId) {
        redis.opsForZSet().remove(k.scopeDeployFollowers(scopeId), followerId);
    }

    /**
     * Number of followers in the waiting room.
     *
     * @param scopeId scope id
     * @return ZCARD of the waiting room
     */
    public int deployFollowerCount(String scopeId) {
        return toInt(redis.opsForZSet().zCard(k.scopeDeployFollowers(scopeId)));
    }

    // -------------------------------------------------------------- pool parameter cache

    /**
     * Reads the pool parameter cache of a scope.
     *
     * @param scopeId scope id
     * @return field -> value (empty when absent)
     */
    public Map<String, String> loadScopeConfig(String scopeId) {
        return stringMap(redis.opsForHash().entries(k.scopeConfig(scopeId)));
    }

    /**
     * Writes the pool parameter cache <b>and registers the scope in the index set</b> (same slot, single
     * transaction, one round trip).
     *
     * <p>Index SADD before HSET (no intermediate state inside the transaction; even when degraded to a
     * non-transactional client the direction "config exists implies it is in the index" holds -- extra
     * index members in the other direction are harmless: {@code load_scope_config} empty -> min_idle=0 ->
     * autoscale/reclaim skip it).
     *
     * @param scopeId scope id
     * @param mapping fields to write (values rendered like Python {@code str(v)})
     */
    public void saveScopeConfig(String scopeId, Map<String, ?> mapping) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : mapping.entrySet()) {
            fields.put(entry.getKey(), pyStr(entry.getValue()));
        }
        transaction(ops -> {
            ops.opsForSet().add(k.scopesIndex(), scopeId);
            ops.opsForHash().putAll(k.scopeConfig(scopeId), fields);
        });
    }

    /**
     * Scope generation +1 (atomic HINCRBY), returns the new generation.
     *
     * <p>The only writer of config_refresh's sunset marker: the mapping of save_scope_config never contains
     * generation (config_sync pushes never reset the generation, it only increases monotonically). A
     * missing key starts at 1. HINCRBY creates the config hash (refresh bumps first and pushes later), so
     * the index SADD is added here as well.
     *
     * @param scopeId scope id
     * @return new generation
     */
    public int bumpGeneration(String scopeId) {
        List<Object> resp = transaction(ops -> {
            ops.opsForSet().add(k.scopesIndex(), scopeId);
            ops.opsForHash().increment(k.scopeConfig(scopeId), "generation", 1L);
        });
        return resp.isEmpty() ? 0 : toInt(resp.get(resp.size() - 1));
    }

    /**
     * Completely forgets a retired, empty scope (empty-shell reclaim of reconcile, 2026-11).
     *
     * <p>Deletes config / drain_until / placeholder ZSET / candidate ZSET / idle SET and SREMs both
     * indexes -- <b>the caller must first make sure the scope has no Pod, no placeholder and no
     * declaration</b> (see {@code ResourceSweeper._sweep_retired_scopes}). declared is not deleted (scopes
     * with a non-empty declaration table are outside the reclaim condition; whole-key delete semantics are
     * in {@code drop_declared}).
     *
     * <p>Why it exists: the config key has no TTL and previously had no delete point at all, so the config
     * of a deleted scope stayed in the database forever -- every config_sync re-pushed min_idle=0 to it and
     * autoscale iterated it every tick (5 of 6 scopes in production were such zombies).
     *
     * @param scopeId scope id
     * @return always true
     */
    public boolean forgetScope(String scopeId) {
        transaction(ops -> {
            ops.delete(Arrays.asList(
                k.scopeConfig(scopeId),
                k.scopeDrainUntil(scopeId),
                k.scopeDeploying(scopeId),
                k.scopePods(scopeId),
                k.scopeIdle(scopeId)));
            ops.opsForSet().remove(k.scopesIndex(), scopeId);
            ops.opsForSet().remove(k.declaredIndex(), scopeId);
        });
        return true;
    }

    /**
     * Drain deadline timestamp; empty = no active drain epoch (or already expired, fallback semantics =
     * reclaim immediately).
     *
     * @param scopeId scope id
     * @return deadline seconds
     */
    public Optional<Long> drainUntil(String scopeId) {
        String raw = redis.opsForValue().get(k.scopeDrainUntil(scopeId));
        return raw != null ? Optional.of(toLong(raw)) : Optional.empty();
    }

    /**
     * Stamps the drain epoch (EX=ttl as crash fallback; normal termination goes through
     * clear_drain_until).
     *
     * @param scopeId scope id
     * @param deadline drain deadline (seconds)
     * @param ttl key TTL in seconds
     */
    public void setDrainUntil(String scopeId, long deadline, long ttl) {
        redis.opsForValue().set(k.scopeDrainUntil(scopeId), String.valueOf(deadline), Duration.ofSeconds(ttl));
    }

    /**
     * Ends the drain epoch.
     *
     * @param scopeId scope id
     */
    public void clearDrainUntil(String scopeId) {
        redis.delete(k.scopeDrainUntil(scopeId));
    }

    /**
     * Whether the registry holds a Pod whose version or generation lags behind the scope's current config.
     *
     * <p>Shared criterion of the drain epoch (stamped by update_pool_config / terminated by reclaim): reads
     * the registry (scope:pods + pod:info), not the SM candidate set -- independent of the order of soft
     * removal. Ghost members (info cleared) do not count as lagging. <b>Declared members are exempt</b>:
     * external Pods are version/generation independent (shape managed by the customer's StatefulSet) and
     * never lag -- otherwise they would falsely trigger a drain epoch (routing supply mode).
     *
     * @param scopeId scope id
     * @return true when a lagging Pod exists
     */
    public boolean hasLaggedPods(String scopeId) {
        Map<String, String> cfg = loadScopeConfig(scopeId);
        String ver = cfg.getOrDefault("deploy_ver", "");
        String gen = cfg.getOrDefault("generation", "");
        Set<String> declared = Set.copyOf(declaredNames(scopeId));
        for (String podId : podIds(scopeId)) {
            if (declared.contains(podId)) {
                continue;
            }
            Map<String, String> info = podInfo(podId);
            if (!info.isEmpty() && (!info.getOrDefault("deploy_ver", "").equals(ver)
                || !info.getOrDefault("generation", "").equals(gen))) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------- external declarations (routing mode)

    /**
     * Writes declarations (HSET overwrite, idempotent; name -> JSON string, see
     * {@link RMKeys#scopeDeclared}). SADDs the declaration index in the same transaction (the enumeration
     * source of {@code declared_scope_ids}).
     *
     * @param scopeId scope id
     * @param entries pod name -> JSON{host, declared_ts}
     */
    public void addDeclared(String scopeId, Map<String, String> entries) {
        if (entries != null && !entries.isEmpty()) {
            transaction(ops -> {
                ops.opsForSet().add(k.declaredIndex(), scopeId);
                ops.opsForHash().putAll(k.scopeDeclared(scopeId), entries);
            });
        }
    }

    /**
     * Every declaration: pod name -> JSON{host, declared_ts}.
     *
     * @param scopeId scope id
     * @return declarations
     */
    public Map<String, String> declaredEntries(String scopeId) {
        return stringMap(redis.opsForHash().entries(k.scopeDeclared(scopeId)));
    }

    /**
     * Declared pod names (sorted, deterministic order).
     *
     * @param scopeId scope id
     * @return sorted names
     */
    public List<String> declaredNames(String scopeId) {
        return sorted(redis.opsForHash().keys(k.scopeDeclared(scopeId)));
    }

    /**
     * Removes some declarations (deregister_pods); returns the number actually removed.
     *
     * <p>When the table becomes empty the declaration index is SREMed (a leftover empty member is harmless
     * itself -- the adopt loop just idles when {@code declared_entries} is empty -- but it is cleaner not to
     * keep it).
     *
     * @param scopeId scope id
     * @param names pod names
     * @return removed count
     */
    public int removeDeclared(String scopeId, List<String> names) {
        if (names == null || names.isEmpty()) {
            return 0;
        }
        int removed = toInt(redis.opsForHash().delete(k.scopeDeclared(scopeId), names.toArray()));
        if (removed > 0 && !Boolean.TRUE.equals(redis.hasKey(k.scopeDeclared(scopeId)))) {
            redis.opsForSet().remove(k.declaredIndex(), scopeId);
        }
        return removed;
    }

    /**
     * Clears the declaration table of the scope (scope deleted / excluded by routing; returns the number
     * of removed fields).
     *
     * <p>Consequence: external Pods lose the version/generation exemption -> the regular gen-lag sunset
     * reclaim takes over (purge still does not physically delete). HDEL per field vs DEL of the whole key:
     * DEL is more thorough (covers unknown leftover fields) and the declared key has no TTL semantics, so
     * deleting it whole is safe. The index is SREMed in the same step.
     *
     * @param scopeId scope id
     * @return number of removed declarations
     */
    public int dropDeclared(String scopeId) {
        Map<String, String> entries = declaredEntries(scopeId);
        if (!entries.isEmpty()) {
            transaction(ops -> {
                ops.delete(k.scopeDeclared(scopeId));
                ops.opsForSet().remove(k.declaredIndex(), scopeId);
            });
        } else {
            redis.opsForSet().remove(k.declaredIndex(), scopeId);
        }
        return entries.size();
    }

    /**
     * Scopes that have an external declaration table (traversal source of the adopt loop) -- reads the
     * index set, never scans the database. Same reasoning as {@link RMKeys#declaredIndex} /
     * {@link #knownScopeIds()}.
     *
     * @return sorted scope ids
     */
    public List<String> declaredScopeIds() {
        return sorted(redis.opsForSet().members(k.declaredIndex()));
    }

    /**
     * Whether the scope has a non-empty config hash.
     *
     * @param scopeId scope id
     * @return true when HLEN &gt; 0
     */
    public boolean hasScopeConfig(String scopeId) {
        return toInt(redis.opsForHash().size(k.scopeConfig(scopeId))) > 0;
    }

    // -------------------------------------------------------------- enumeration / reconciliation

    /**
     * Every registered pod id (sorted).
     *
     * @return sorted pod ids
     */
    public List<String> allPodIds() {
        return sorted(redis.opsForSet().members(k.podsAll()));
    }

    /**
     * Scope of a Pod (empty string when unknown).
     *
     * @param podId Pod id
     * @return scope id
     */
    public String podScope(String podId) {
        return s(redis.opsForHash().get(k.podInfo(podId), "scope_id"));
    }

    /**
     * The info hash of a Pod (empty when absent).
     *
     * @param podId Pod id
     * @return field -> value
     */
    public Map<String, String> podInfo(String podId) {
        return stringMap(redis.opsForHash().entries(k.podInfo(podId)));
    }

    /**
     * Idle Pods of a scope (sorted).
     *
     * @param scopeId scope id
     * @return sorted pod ids
     */
    public List<String> idlePods(String scopeId) {
        return sorted(redis.opsForSet().members(k.scopeIdle(scopeId)));
    }

    /**
     * Idle start timestamp of a Pod (0 when absent).
     *
     * @param podId Pod id
     * @return seconds
     */
    public long idleSince(String podId) {
        return toLong(redis.opsForValue().get(k.podIdleSince(podId)));
    }

    /**
     * Reconcile self-healing: SET NX idle_since only when missing (never refreshes an existing timer).
     *
     * <p>An "idle member without timer" left by a crash between EXEC(SADD) and SET idle_since of the
     * no-Lua release restarts its timer here (reclaim recovers age-based reclaim); racing with an in-flight
     * release is harmless (if NX lands first, release overwrites it with a same-moment value).
     *
     * @param podId Pod id
     * @param now timestamp (seconds)
     * @return true when the key was set
     */
    public boolean setIdleSinceIfAbsent(String podId, long now) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(k.podIdleSince(podId), String.valueOf(now)));
    }

    /**
     * Number of registered Pods of the scope (ZCARD).
     *
     * @param scopeId scope id
     * @return count
     */
    public int podCount(String scopeId) {
        return toInt(redis.opsForZSet().zCard(k.scopePods(scopeId)));
    }

    /**
     * Every pod_id of the scope in creation order (used by followers to detect the leader's registration
     * progress).
     *
     * @param scopeId scope id
     * @return pod ids
     */
    public List<String> podIds(String scopeId) {
        Set<String> members = redis.opsForZSet().range(k.scopePods(scopeId), 0, -1);
        return members == null ? new ArrayList<>() : new ArrayList<>(members);
    }

    /**
     * Number of deploying placeholders (ZCARD).
     *
     * @param scopeId scope id
     * @return count
     */
    public int deployingCount(String scopeId) {
        return toInt(redis.opsForZSet().zCard(k.scopeDeploying(scopeId)));
    }

    /**
     * Every scope known to the RM (traversal source of autoscale / reclaim / reconcile / evaluation).
     *
     * <p><b>Reads the index set with SMEMBERS: one round trip, independent of database size.</b> Before
     * 2026-11 this was {@code SCAN MATCH {prefix}resource:scope:*:config} -- cost proportional to the whole
     * key count rather than the hits; on the shared production Redis (DBSIZE=1.13 million) a single run
     * measured 390s for 6 hits. Six call sites (autoscale/reclaim every second, reconcile twice,
     * sys_sample, sys_eval, config_sync spread 3) kept scanning concurrently and slowed each other until
     * every tick timed out: reclaim/sys_sample did not finish a single tick for 1000+ ticks (a timeout
     * restarts from cursor 0, a self-sustaining storm) and raised the latency of ordinary commands 100x.
     * See .agents/agent-docs/features/2026-11-scope-index-no-scan.md.
     *
     * <p>Existing databases without the index are backfilled by {@code reindex_scopes} (one-off at startup,
     * mutually exclusive lease); drift self-heals because every config_sync push re-SADDs.
     *
     * @return sorted scope ids
     */
    public List<String> knownScopeIds() {
        return sorted(redis.opsForSet().members(k.scopesIndex()));
    }

    /**
     * Full-database SCAN enumeration of scopes (<b>backfill/diagnostics only</b>; steady state uses
     * known_scope_ids).
     *
     * <p>Paging is driven by the client cursor (Python {@code scan_iter}: under cluster the SCAN covers
     * every master and the cursor is per node -- hand-written loops once passed the whole node->cursor dict
     * back as the cursor, see 2026-09-20 issue #4581).
     *
     * @return sorted distinct scope ids
     */
    public List<String> scanScopeIds() {
        return scanSuffix("config");
    }

    /**
     * Full-database SCAN enumeration of declaration-table scopes (backfill/diagnostics only, same as
     * scan_scope_ids).
     *
     * @return sorted distinct scope ids
     */
    public List<String> scanDeclaredScopeIds() {
        return scanSuffix("declared");
    }

    private List<String> scanSuffix(String suffix) {
        String pattern = prefix() + "resource:scope:*:" + suffix;
        Set<String> scopeIds = new TreeSet<>();
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(State.REINDEX_SCAN_COUNT).build();
        try (Cursor<String> cursor = redis.scan(options)) {
            while (cursor.hasNext()) {
                // {resource_manager}:resource:scope:{scope_id}:<suffix> -> scope_id
                String[] parts = cursor.next().split(":", -1);
                scopeIds.add(parts[parts.length - 2]);
            }
        }
        return new ArrayList<>(scopeIds);
    }

    /**
     * Same as {@code reindexScopes(false)}.
     *
     * @return number of backfilled scopes, -1 when skipped
     */
    public int reindexScopes() {
        return reindexScopes(false);
    }

    /**
     * Migration of existing databases: one full SCAN that backfills existing scopes into the index sets.
     *
     * <p>Returns the number of backfilled scopes; {@code -1} = skipped this time (already backfilled, or
     * another replica holds the lease).
     * <ul>
     * <li>Idempotent and <b>paid only once per Redis</b> (the completion marker has no TTL); replicas
     * starting together are mutually excluded by the lease (TTL {@link State#REINDEX_LEASE_TTL}); a crash
     * midway leaves no completion marker -> retried on the next start after the lease expires.</li>
     * <li>{@code force=true} skips marker and lease (manual repair of index drift by operators).</li>
     * <li>Callers should <b>run it in the background</b>: on a big shared database this scan can take
     * minutes and must not block readiness.</li>
     * </ul>
     *
     * @param force skip marker and lease
     * @return number of backfilled scopes, -1 when skipped
     */
    public int reindexScopes(boolean force) {
        if (!force) {
            String done = redis.opsForValue().get(k.scopesReindexed());
            if (done != null && !done.isEmpty()) {
                return -1;
            }
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(
                k.scopesReindexLease(), "1", Duration.ofSeconds(State.REINDEX_LEASE_TTL)))) {
                return -1;
            }
        }
        long t0 = System.nanoTime();
        List<String> configIds = scanScopeIds();
        List<String> declaredIds = scanDeclaredScopeIds();
        transaction(ops -> {
            if (!configIds.isEmpty()) {
                ops.opsForSet().add(k.scopesIndex(), configIds.toArray(new String[0]));
            }
            if (!declaredIds.isEmpty()) {
                ops.opsForSet().add(k.declaredIndex(), declaredIds.toArray(new String[0]));
            }
            ops.opsForValue().set(k.scopesReindexed(), "1");
        });
        LOG.info("rm scope index rebuilt from full scan: scopes={} declared={} duration_ms={} force={} "
                + "(one-off migration; steady state reads the index set)",
            configIds.size(), declaredIds.size(), String.format("%.0f", (System.nanoTime() - t0) / 1_000_000.0),
            force ? "True" : "False");
        return configIds.size();
    }

    // -------------------------------------------------------------- health probing (scenario N)

    /**
     * Consecutive failures +1, returns the current count.
     *
     * @param podId Pod id
     * @return failure count
     */
    public int bumpHealthFail(String podId) {
        return toInt(redis.opsForValue().increment(k.podHealthFails(podId)));
    }

    /**
     * Resets the consecutive failure counter.
     *
     * @param podId Pod id
     */
    public void resetHealthFail(String podId) {
        redis.delete(k.podHealthFails(podId));
    }

    /**
     * Read-only diagnostics: current consecutive failures (used by /visualization/scope).
     *
     * @param podId Pod id
     * @return failure count
     */
    public int healthFails(String podId) {
        return toInt(redis.opsForValue().get(k.podHealthFails(podId)));
    }

    // -------------------------------------------------------------- leader locks

    /**
     * SET NX EX lock.
     *
     * @param key lock key
     * @param ttl TTL in seconds
     * @param token owner token
     * @return true when acquired
     */
    public boolean tryLock(String key, long ttl, String token) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, token, Duration.ofSeconds(ttl)));
    }

    /**
     * Whether the lock is held (a follower decides that the leader gave up / failed: lock free and no
     * progress).
     *
     * @param key lock key
     * @return true when held
     */
    public boolean lockHeld(String key) {
        String value = redis.opsForValue().get(key);
        return value != null && !value.isEmpty();
    }

    /**
     * Releases the lock (owner only, never deletes someone else's lock). No-Lua mode uses the equivalent
     * watch_cas.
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

    // -------------------------------------------------------------- helpers

    /** Runs the queued commands inside MULTI/EXEC (Python {@code pipeline(transaction=True)}). */
    private List<Object> transaction(Consumer<RedisOperations<String, String>> queue) {
        List<Object> replies = redis.execute(new SessionCallback<List<Object>>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> List<Object> execute(RedisOperations<K, V> operations) throws DataAccessException {
                RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                ops.multi();
                queue.accept(ops);
                return ops.exec();
            }
        });
        return replies == null ? new ArrayList<>() : replies;
    }

    /** Python {@code util.s}: Redis value -> str (None -> ""). */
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
     * Python {@code util.to_int}: safe int conversion with default 0 (Python {@code int()} parsing rules:
     * surrounding whitespace, sign and digit underscores accepted; anything else falls back to 0).
     */
    private static int toInt(Object value) {
        return Util.toInt(value);
    }

    /** Same as {@link #toInt(Object)} for wide values (timestamps). */
    private static long toLong(Object value) {
        return Util.toLong(value, 0L);
    }

    /** Renders a script argument the way redis-py encodes it (str of the value). */
    private static String argString(Object value) {
        return value == null ? "" : pyStr(value);
    }

    /** Python {@code str(v)} for the scalar types written to Redis. */
    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean bool) {
            return bool ? "True" : "False";
        }
        return value.toString();
    }

    private static Map<String, String> stringMap(Map<Object, Object> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<Object, Object> entry : raw.entrySet()) {
                out.put(s(entry.getKey()), s(entry.getValue()));
            }
        }
        return out;
    }

    private static List<String> sorted(Set<?> members) {
        Set<String> out = new TreeSet<>();
        if (members != null) {
            for (Object member : members) {
                out.add(s(member));
            }
        }
        return new ArrayList<>(out);
    }
}
