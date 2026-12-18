/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import java.time.LocalDateTime;

/**
 * Port of agent_runtime/evaluation/rules.py (dataclass ScopeConfigView).
 *
 * <p>Config view of one scope (assembled by the evaluator from the routing snapshot + RM derivations; pure data).
 *
 * @param scopeId scope id
 * @param templateId template id
 * @param expiresAt naive UTC expiry, or null for never
 * @param scopeConcurrency scope concurrency
 * @param podConcurrency pod concurrency
 * @param sessionTtl session TTL in seconds
 * @param podTtl pod TTL in seconds
 * @param minIdlePods minimum idle pods
 * @param maxPods derived value ({@code ceil(sc/pc)}, computed from the Template property)
 * @param phase phase classification of the collector
 * @param rmMinIdle value effective on the RM side (used for the orphan check)
 * @since 2026-12-18
 */
public record ScopeConfigView(
        String scopeId,
        String templateId,
        LocalDateTime expiresAt,
        int scopeConcurrency,
        int podConcurrency,
        int sessionTtl,
        int podTtl,
        int minIdlePods,
        int maxPods,
        String phase,
        int rmMinIdle) {
}
