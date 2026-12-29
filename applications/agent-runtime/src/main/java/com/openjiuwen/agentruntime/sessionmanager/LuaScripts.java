/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of agent_runtime/session_manager/lua_scripts.py.
 *
 * <p>The Lua scripts of the Session Manager (every runtime state change, atomic). The script bodies
 * live verbatim in {@code src/main/resources/lua/session_manager/*.lua} and are loaded once here.
 *
 * <p>Conventions:
 * <ul>
 * <li>scripts do not use KEYS for data (keys are built inside the script from {@code prefix}); the
 * prefix carries its own hash tag ({@code {session_manager}:}), so under Redis Cluster the whole SM
 * key space shares one slot -- every key a script touches is local to the node and multi-key atomic
 * semantics still hold when sharded;</li>
 * <li>{@code ARGV[1]} is always the key prefix (for example {@code {session_manager}:});</li>
 * <li>the return value is a flat array of strings (decoded by the caller).</li>
 * </ul>
 *
 * <p>Script list (semantics follow SM design section 5.1, item by item):
 * <ul>
 * <li>{@link #LUA_ROUTE_PLACE}: atomic route core -- affinity extension / rebind re-resolution /
 * gates / first-fit / commit;</li>
 * <li>{@link #LUA_EVICT}: the only session removal primitive (delete from all four places);</li>
 * <li>{@link #LUA_REBIND}: atomic rebind of a temporary route key (real id backfill of
 * session.create, see below);</li>
 * <li>{@link #LUA_TOUCH}: keep-alive extension (lazy evict fallback; ttl read in place from the
 * session HASH);</li>
 * <li>{@link #LUA_SWEEP_IDLE_NOTIFY}: atomic core of the empty-Pod pass: SCARD==0 check + NX dedup +
 * ZREM out of the candidates;</li>
 * <li>{@link #LUA_REGISTER_POD}: register a new Pod after a successful acquire (write all three
 * registrations + admission order);</li>
 * <li>{@link #LUA_CLEANUP_POD}: notify_pod_dead clears all registrations of the (scope, pod).</li>
 * </ul>
 *
 * <p>LUA_REBIND background: the gateway's session.create takes a slot via route with a temporary key
 * ({@code sess_*} / {@code webhttp_*} / an identity composite string); once the AgentServer returns
 * the real session id, the gateway calls this script before handing the create response back to the
 * caller, to move the slot atomically to the real id -- fixing double counting (the temporary key
 * lingering until session_ttl expires) and broken affinity (a fresh placement of the real id may
 * land on another Pod while the session metadata was written on the Pod that actually served the
 * create). Returned actions:
 * <ul>
 * <li>{@code noop}: from does not exist (expired and collected by the sweeper / already moved) --
 * idempotent;</li>
 * <li>{@code rubble}: rubble self-defence (same as LUA_EVICT);</li>
 * <li>{@code evicted}: to is empty (create failed, evict) or the bound Pod registration is gone --
 * only from is cleared;</li>
 * <li>{@code overtaken}: to already has its own binding (the first chat.send placed it first) --
 * only from is cleared, to is kept;</li>
 * <li>{@code rebound}: move succeeded: the four-place invariant moves from from to to as a whole,
 * TTL refreshed.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public final class LuaScripts {
    /** Classpath directory of the scripts (compile-time constant, so usable during static init). */
    private static final String RESOURCE_DIR = "lua/session_manager/";

    /**
     * Atomic route core. ARGV: prefix, session_id, scope_id, expiry_ts, session_ttl,
     * scope_concurrency, pod_concurrency, max_pods, now.
     */
    public static final String LUA_ROUTE_PLACE = load("route_place.lua");

    /** Session removal primitive. Argv: prefix, session_id. */
    public static final String LUA_EVICT = load("evict.lua");

    /**
     * Atomic rebind of a temporary route key. Argv: prefix, from_session_id, to_session_id (empty
     * string = evict), now, default_session_ttl.
     */
    public static final String LUA_REBIND = load("rebind.lua");

    /** Keep-alive extension. Argv: prefix, session_id, now, default_session_ttl. */
    public static final String LUA_TOUCH = load("touch.lua");

    /** Empty-Pod pass core. Argv: prefix, scope_id, pod_id (idle_notified TTL fixed at 60s). */
    public static final String LUA_SWEEP_IDLE_NOTIFY = load("sweep_idle_notify.lua");

    /** Pod registration. Argv: prefix, scope_id, pod_id, sse_url, deploy_ver. */
    public static final String LUA_REGISTER_POD = load("register_pod.lua");

    /**
     * Argv: prefix, scope_id, pod_id -- notify_pod_dead clears all registrations of this (scope,pod)
     * (session eviction is done first by the caller, one LUA_EVICT per session; this only clears the
     * three registrations + the Pod keys).
     */
    public static final String LUA_CLEANUP_POD = load("cleanup_pod.lua");

    /**
     * All scripts by constant name, in declaration order (the Java counterpart of
     * {@code vars(lua_scripts)} filtered on the {@code LUA_} prefix; used for diagnostics).
     */
    public static final Map<String, String> BY_NAME;

    static {
        Map<String, String> byName = new LinkedHashMap<>();
        byName.put("LUA_ROUTE_PLACE", LUA_ROUTE_PLACE);
        byName.put("LUA_EVICT", LUA_EVICT);
        byName.put("LUA_REBIND", LUA_REBIND);
        byName.put("LUA_TOUCH", LUA_TOUCH);
        byName.put("LUA_SWEEP_IDLE_NOTIFY", LUA_SWEEP_IDLE_NOTIFY);
        byName.put("LUA_REGISTER_POD", LUA_REGISTER_POD);
        byName.put("LUA_CLEANUP_POD", LUA_CLEANUP_POD);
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
