/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.Optional;

/**
 * Port of agent_runtime/redis_lua_mode.py.
 *
 * <p>Process-wide default of the Redis Lua / no-Lua mode (the AGENT_RUNTIME_REDIS_LUA propagation chain).
 *
 * <p>Switch semantics (explicit on/off only, no auto-detection):
 * <ul>
 * <li>{@code AGENT_RUNTIME_REDIS_LUA=on} (default): all Lua paths, byte-for-byte identical to existing
 * behaviour;</li>
 * <li>{@code AGENT_RUNTIME_REDIS_LUA=off}: the SM/RM state layers use the WATCH/MULTI/EXEC implementation without
 * Lua, and the framework layer (locks/leader election) memoizes the same choice (an environment that forbids EVAL
 * sends no probing command).</li>
 * </ul>
 *
 * <p>Production chain: the orchestrator system context's start sets it from {@link AgentRuntimeConfig} (before
 * any eval); SessionState/ResourceState do not decide at construction but read it lazily at the first eval and
 * pin it. Tests/verify scripts may pass {@code useLua=false} explicitly or call {@link #setDefault(boolean)} to
 * simulate the process configuration. Unset means Lua (existing behaviour).
 *
 * @since 2026-12-18
 */
public final class RedisLuaMode {
    /** {@code null} = unset (= Lua, existing behaviour; the process default is only set by start()). */
    private static volatile Boolean defaultUseLua;

    private RedisLuaMode() {
    }

    /**
     * Sets the process-wide default (called by start() from the configuration; tests may call it directly).
     *
     * @param useLua whether Lua scripts are used
     */
    public static void setDefault(boolean useLua) {
        defaultUseLua = useLua;
    }

    /**
     * Reads the process-wide default.
     *
     * @return the default, empty when unset (callers treat empty as Lua)
     */
    public static Optional<Boolean> getDefault() {
        return Optional.ofNullable(defaultUseLua);
    }

    /**
     * Clears the process-wide default (test isolation; restores the "unset = Lua" semantics).
     */
    public static void clearDefault() {
        defaultUseLua = null;
    }
}
