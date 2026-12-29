/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.openjiuwen.agentruntime.Config;

/**
 * Port of agent_runtime/evaluation/state.py (module-level functions and constants).
 *
 * <p>Evaluation domain Redis key schema (aligned with the SM/RM state facade pattern).
 *
 * <p>The prefix {@code {agent_runtime:eval}} is a Redis Cluster <b>hash tag</b>: all eval keys land in the
 * same slot; on a single instance / sentinel / fake redis {@code {}} has no meaning, so one set of key names
 * serves both deployments (same dual form as {@code {session_manager}} / {@code {resource_manager}}).
 *
 * <p><b>Only single-key commands, zero Lua</b>: there is no cross-slot EVAL problem; scope_id is validated by
 * SCOPE_ID_RE which forbids the brace characters, so it cannot break the tag.
 *
 * <p>Key table:
 * <ul>
 *   <li>{@code sample:scope:{sid}} - ZSET (member = compact JSON with t, score = t seconds), TTL 25h refreshed
 *       on every sample: per-scope trend samples (written by sys_sample every 30s).</li>
 *   <li>{@code ct:scope:{sid}} - HASH (counter fields), TTL 25h refreshed on every write: per-scope request /
 *       event counters aggregated over all replicas.</li>
 *   <li>{@code report:latest} - STRING (report JSON), no TTL: the latest evaluation report.</li>
 *   <li>{@code report:history} - ZSET (member = slim report JSON, score = ts), TTL 30d (keeps the latest 200):
 *       evaluation report history.</li>
 * </ul>
 *
 * <p>Once a scope stops being sampled / counted its keys expire naturally, so no leftover cleanup is needed.
 *
 * @since 2026-12-18
 */
public final class State {
    /** Key TTL: 24h sample window + 1h slack (refreshed on every write; expires after the scope disappears). */
    public static final int SAMPLE_TTL_SEC = 25 * 3600;

    /** Report history retention (30d TTL + capacity 200 double guard: bounded ZSET size, TTL as backstop). */
    public static final int REPORT_TTL_SEC = 30 * 24 * 3600;

    /** Maximum number of entries kept in the report history ZSET. */
    public static final int REPORT_HISTORY_MAX = 200;

    /** Hash-tag segment appended to the user key prefix. */
    public static final String EVAL_TAG = "{agent_runtime:eval}";

    private State() {
    }

    /**
     * Evaluation key prefix: user key prefix + {@code {agent_runtime:eval}}.
     *
     * @param config application config providing the user key prefix
     * @return the prefix without a trailing colon
     */
    public static String keyPrefix(Config config) {
        return keyPrefix(config.userKeyPrefix());
    }

    /**
     * Evaluation key prefix built from an explicit user key prefix.
     *
     * @param userKeyPrefix user-level prefix (may be empty)
     * @return the prefix without a trailing colon
     */
    public static String keyPrefix(String userKeyPrefix) {
        return userKeyPrefix + EVAL_TAG;
    }
}
