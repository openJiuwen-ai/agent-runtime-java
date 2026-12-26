/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * Port of agent_runtime/session_manager/state.py (module-level constants and functions).
 *
 * <p>Holds the slow-eval threshold and the diagnostic script tag helper shared by
 * {@link SessionState} and the no-Lua implementation.
 *
 * @since 2026-12-18
 */
public final class State {
    /** A single Lua eval longer than this logs a warning (Redis latency probe; normally below 1 ms). */
    public static final double SLOW_EVAL_MS = 200.0;

    private State() {
    }

    /**
     * Lua source to constant name (diagnostics; an unknown source returns an 8-character
     * fingerprint).
     *
     * @param script Lua source
     * @return the {@code LUA_*} constant name, or the first 8 hex characters of the MD5 of the source
     */
    public static String scriptTag(String script) {
        for (Map.Entry<String, String> entry : LuaScripts.BY_NAME.entrySet()) {
            if (entry.getValue().equals(script)) {
                return entry.getKey();
            }
        }
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] digest = md5.digest(String.valueOf(script).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            // MD5 is mandatory on every Java platform; reaching this is a broken JRE.
            throw new IllegalStateException("MD5 digest unavailable", e);
        }
    }
}
