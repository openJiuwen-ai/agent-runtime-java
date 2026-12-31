/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * An action a caller asks the runtime to perform.
 *
 * @since 0.1.6
 */
public enum ControlAction {
    /** Stop the run that is in progress. The goal stays open and can run again. */
    CANCEL_RUN,
    /** Ask the agent to close the goal. Work already sent to an external system is not undone. */
    CANCEL_GOAL,
    /** Ask the agent to put the goal aside. The goal stays open and can run again. */
    PAUSE_GOAL,
    /** Explicitly resume an already suspended goal. */
    RESUME_GOAL
}
