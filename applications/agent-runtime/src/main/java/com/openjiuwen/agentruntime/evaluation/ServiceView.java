/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

/**
 * Port of agent_runtime/evaluation/rules.py (dataclass ServiceView).
 *
 * <p>Service-level config summary (input of the static rules). After the 2026-09 scenario F fast-fail there is
 * no wait queue and the scope_full_timeout concept was removed (the former S-TIMEOUT-TTL-RATIO rule was dropped
 * with it).
 *
 * @param podBudget cluster AgentServer pod budget; 0 disables the S-POD-BUDGET rule
 * @since 2026-12-18
 */
public record ServiceView(int podBudget) {

    /**
     * Default view ({@code pod_budget=0}).
     */
    public ServiceView() {
        this(0);
    }
}
