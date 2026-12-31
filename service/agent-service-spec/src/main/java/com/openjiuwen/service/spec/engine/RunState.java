/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * State of one run.
 *
 * <p>A run is one execution of the agent for a goal. Whether the goal waits for something is not
 * a property of the run; see {@link GoalExecutionView}.
 *
 * @since 0.1.6
 */
public enum RunState {
    /** The agent is executing. */
    RUNNING,
    /** The agent finished. */
    ENDED,
    /** The agent failed. */
    FAILED,
    /** The run was stopped before the agent finished. */
    CANCELLED;

    /**
     * Whether the state is final.
     *
     * @return {@code true} when the run can no longer change
     */
    public boolean isFinal() {
        return this != RUNNING;
    }
}
