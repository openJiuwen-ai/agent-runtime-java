/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of agent_runtime/evaluation/collector.py (module-level constants).
 *
 * <p>Evaluation data collection: hot-path in-memory buffer + scope inventory + periodic sampling. The two roles
 * live in {@link ScopeTelemetryBuffer} and {@link EvaluationCollector}.
 *
 * <p>touch is not bucketed per scope: it would need an extra {@code HGET session:{id}} to look up the scope
 * (one more hop on the hot path), and touch produces no capacity pressure signal, so evaluation does not use it
 * (trade-off documented in the spec).
 *
 * @since 2026-12-18
 */
public final class Collector {
    /**
     * Upper bound of distinct scopes in the buffer (defence against keys created by writing Redis directly; the
     * normal scope set is pushed in full by config_sync and is naturally bounded). Beyond it the oldest is
     * evicted with a one-time warning.
     */
    static final int BUFFER_MAX_SCOPES = 1024;

    /** Flusher period in seconds (constant, no env: raising eval_sample_interval already reduces load). */
    public static final double FLUSH_INTERVAL_SEC = 5.0;

    /**
     * Wall-clock limit of one flush in seconds (defence against Redis jitter; on timeout the rest waits for the
     * next round, counts are delayed but not lost).
     */
    public static final double FLUSH_TIMEOUT_SEC = 10.0;

    /**
     * Counted error code to HASH field (whitelist: only error codes with capacity meaning are aggregated; after
     * the 2026-09 scenario F fast-fail, SCOPE_FULL_TIMEOUT / SCOPE_QUEUE_FULL were merged into SCOPE_FULL).
     */
    static final Map<String, String> ERROR_FIELDS = orderedMap(
        "SCOPE_FULL", "route_err_scope_full",
        "NO_POD_AVAILABLE", "route_err_no_pod_available");

    /** Acquire outcome (normalised to the first word) to HASH field. */
    static final Map<String, String> ACQUIRE_FIELDS = orderedMap(
        "need_acquire", "acq_need_acquire",
        "reuse", "acq_reuse",
        "deployed", "acq_deployed",
        "follower_reuse", "acq_follower_reuse",
        "max_reached", "acq_max_reached",
        "error", "acq_error");

    /** Background task state transition events (written directly by the RM, low frequency) to HASH field. */
    static final Map<String, String> EVENT_FIELDS = orderedMap(
        "autoscale_deployed", "ev_autoscale_deployed",
        "autoscale_deploy_error", "ev_autoscale_deploy_error",
        "reclaimed", "ev_reclaimed",
        "pod_dead", "ev_pod_dead");

    // Scope phase classification (shared by visualization and evaluation; orphan = config key only in the RM).

    /** Active scope. */
    public static final String PHASE_ACTIVE = "active";

    /**
     * Scope expired or its template is a dangling reference (lifecycle = existence + expires_at).
     */
    public static final String PHASE_DISABLED = "disabled";

    /** The snapshot does not contain the scope but the RM config is left over. */
    public static final String PHASE_ORPHAN_RM = "orphan_rm";

    /** The snapshot has the scope active but the RM has no config key. */
    public static final String PHASE_MISSING_RM_CFG = "missing_rm_cfg";

    private Collector() {
    }

    private static Map<String, String> orderedMap(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
