/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of agent_runtime/resource_manager/lua_scripts.py.
 *
 * <p>The 7 Lua scripts of the Resource Manager (every orchestration state change, atomic). The script
 * bodies live verbatim in {@code src/main/resources/lua/resource_manager/*.lua} and are loaded once here.
 *
 * <p>Conventions are the same as the SM: {@code ARGV[1]} is always the key prefix
 * ({@code {resource_manager}:}; the hash tag puts the whole key space into one slot under cluster); the
 * return value is a flat array of strings.
 *
 * <p>Script list (semantics follow RM design section 5.1):
 * <ul>
 * <li>{@link #LUA_ACQUIRE}: warm Pod reuse (deploy_ver + generation filter; declared members are exempt
 * -- in routing mode external Pods are version independent) / max_pods check (deploying placeholders
 * included) / placeholder;</li>
 * <li>{@link #LUA_PLACEHOLDER}: autoscale-only placeholder (max_pods check + placeholder, never touches
 * the idle pool);</li>
 * <li>{@link #LUA_REGISTER}: registration after a successful deploy (info / scope:pods / pods:all, clears
 * the placeholder; hot standbys enter idle; generation is stamped server-side with the scope's current
 * generation at registration time; external=1 stores the external marker -- the purge path skips the
 * physical delete based on it);</li>
 * <li>{@link #LUA_RELEASE}: idle_consider: move into the idle warm pool + start the pod_ttl timer
 * (idempotent);</li>
 * <li>{@link #LUA_POP_IDLE}: busy occupation pops the Pod out of the idle warm pool (a follower takes
 * over the leader's hot-standby Pod; idempotent);</li>
 * <li>{@link #LUA_PURGE}: clears every RM key after Pod death / reclaim (idempotent);</li>
 * <li>{@link #LUA_DEPLOY_FOLLOWER_GATE}: atomic admission to the waiting room of deploy lock losers
 * (ZSET + deadline, capped at pod_concurrency-1; clear expired members first, then ZADD first +
 * over-limit self-withdrawal -- atomic gate discipline, check-then-add is forbidden).</li>
 * </ul>
 *
 * <p>Placeholders (deploying) and the waiting queue share the <b>ZSET + deadline</b> semantics: score =
 * placeholder expiry timestamp; the gate first ZREMRANGEBYSCOREs crash leftovers (after a hard process
 * crash no in-process cleanup exists, so the next gate / periodic task must self-heal), then ZADDs first
 * and self-withdraws when ZCARD exceeds the limit.
 */
public final class LuaScripts {
    /** Classpath directory of the scripts. */
    private static final String RESOURCE_DIR = "lua/resource_manager/";

    /** Argv: prefix, scope_id, deploy_ver, deploy_token, deadline, now. */
    public static final String LUA_ACQUIRE = load("acquire.lua");

    /**
     * Argv: prefix, scope_id, deploy_token, deadline, now. Autoscale-only placeholder: check max_pods
     * (deploying placeholders included) + place the placeholder, never touching the idle pool (the reuse
     * branch of LUA_ACQUIRE pops a matching warm Pod out of idle; refilling hot standbys must not consume
     * the warm pool).
     */
    public static final String LUA_PLACEHOLDER = load("placeholder.lua");

    /**
     * Argv: prefix, pod_id, scope_id, pod_sse_url, pod_ip, namespace, deploy_ver, deploy_token,
     * idle_flag(0/1), now, sse_port, health_path, external(0/1).
     */
    public static final String LUA_REGISTER = load("register.lua");

    /** Argv: prefix, pod_id, scope_id, now. */
    public static final String LUA_RELEASE = load("release.lua");

    /** Argv: prefix, pod_id, scope_id. */
    public static final String LUA_POP_IDLE = load("pop_idle.lua");

    /** Argv: prefix, pod_id. */
    public static final String LUA_PURGE = load("purge.lua");

    /**
     * Argv: prefix, scope_id, follower_id, max_followers, deadline, now. Atomic admission to the waiting
     * room of deploy lock losers (followers). The ZSET uses the deadline (second-level timestamp) as
     * score: first ZREMRANGEBYSCORE clears expired members (fallback for a crashed waiting process,
     * nothing leaks), then ZADD first + ZCARD over-limit self-withdrawal (simultaneous arrivals cannot be
     * over-admitted).
     */
    public static final String LUA_DEPLOY_FOLLOWER_GATE = load("deploy_follower_gate.lua");

    /**
     * All scripts by constant name, in declaration order (the Java counterpart of {@code vars(lua_scripts)}
     * filtered on the {@code LUA_} prefix; used for diagnostics).
     */
    public static final Map<String, String> BY_NAME;

    static {
        Map<String, String> byName = new LinkedHashMap<>();
        byName.put("LUA_ACQUIRE", LUA_ACQUIRE);
        byName.put("LUA_PLACEHOLDER", LUA_PLACEHOLDER);
        byName.put("LUA_REGISTER", LUA_REGISTER);
        byName.put("LUA_RELEASE", LUA_RELEASE);
        byName.put("LUA_POP_IDLE", LUA_POP_IDLE);
        byName.put("LUA_PURGE", LUA_PURGE);
        byName.put("LUA_DEPLOY_FOLLOWER_GATE", LUA_DEPLOY_FOLLOWER_GATE);
        BY_NAME = Collections.unmodifiableMap(byName);
    }

    private LuaScripts() {
    }

    private static String load(String fileName) {
        String path = RESOURCE_DIR + fileName;
        try (InputStream in = LuaScripts.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("missing Lua resource: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read Lua resource: " + path, e);
        }
    }
}
