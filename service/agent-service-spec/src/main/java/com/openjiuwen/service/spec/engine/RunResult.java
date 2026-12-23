/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Outcome of one run, used to build a synchronous response.
 *
 * @param runId run identifier
 * @param goalId goal the run belongs to; {@code null} for a run without a goal
 * @param state final state of the run
 * @param result what the agent returned; {@code null} when there is nothing
 * @param error description of a failure; {@code null} when there is none
 * @since 0.1.6
 */
public record RunResult(String runId, String goalId, RunState state, Object result, RuntimeError error) {

    public RunResult {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        if (state == null) {
            throw new IllegalArgumentException("state is required");
        }
    }

    /**
     * Whether the run ended normally.
     *
     * @return {@code true} when the state is {@link RunState#ENDED}
     */
    public boolean isSucceeded() {
        return state == RunState.ENDED;
    }
}
