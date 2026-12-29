/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * Port of agent_runtime/resource_manager/state.py (module-level constants and {@code _script_tag}).
 *
 * <p>The classes of the module are {@link RMKeys} (key schema) and {@link ResourceState} (state facade).
 */
public final class State {

    /**
     * Deadline of a deploying placeholder (aligned with the orchestrator's DEPLOY_LOCK_TTL=360: covers
     * ready_timeout 300s + margin; crash leftovers self-heal through this window).
     */
    public static final int DEPLOY_TOKEN_TTL = 360;

    /** A single Lua eval slower than this logs a warning (i.e. a Redis latency probe; normally &lt;1ms). */
    public static final double SLOW_EVAL_MS = 200.0;

    /**
     * Page size of the full-database SCAN of the scope index backfill (migration / manual repair). <b>Only
     * used on the reindex path</b> -- steady-state enumeration reads the index sets with SMEMBERS and never
     * scans the database (2026-11 production incident: on a shared Redis with DBSIZE=1.13 million a single
     * {@code SCAN MATCH} full traversal took 390s, see
     * .agents/agent-docs/features/2026-11-scope-index-no-scan.md). The page size went from 200 to 2000:
     * an order of magnitude fewer backfill round trips while each page still costs sub-millisecond time on
     * the server.
     */
    public static final int REINDEX_SCAN_COUNT = 2000;

    /**
     * TTL of the backfill mutual-exclusion lease (prevents several replicas scanning at once; retryable
     * after a crash once it expires).
     */
    public static final int REINDEX_LEASE_TTL = 1800;

    private State() {
    }

    /**
     * Lua source -> constant name (diagnostics; an unknown source returns an 8-character fingerprint).
     *
     * @param script Lua source
     * @return constant name or md5 prefix
     */
    public static String scriptTag(String script) {
        for (Map.Entry<String, String> entry : LuaScripts.BY_NAME.entrySet()) {
            if (entry.getValue().equals(script)) {
                return entry.getKey();
            }
        }
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(script.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }
}
