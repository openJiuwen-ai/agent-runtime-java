/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Error codes the runtime reports.
 *
 * @since 0.1.6
 */
public final class RuntimeErrorCode {

    /** The agent is not registered. */
    public static final String UNKNOWN_AGENT = "UNKNOWN_AGENT";

    /** The goal does not exist. */
    public static final String GOAL_NOT_FOUND = "GOAL_NOT_FOUND";

    /** The run does not exist. */
    public static final String RUN_NOT_FOUND = "RUN_NOT_FOUND";

    /** The input or command is not valid. */
    public static final String INVALID_INPUT = "INVALID_INPUT";

    /** The target of an input or command does not belong to the caller. */
    public static final String TARGET_FORBIDDEN = "TARGET_FORBIDDEN";

    /** The goal is closed and cannot accept the input. */
    public static final String GOAL_CLOSED = "GOAL_CLOSED";

    /** The runtime has no capacity to accept the input. */
    public static final String OVERLOADED = "OVERLOADED";

    /** The operation is not supported. */
    public static final String UNSUPPORTED = "UNSUPPORTED";

    /** The input has been admitted already, but this turn cannot be replayed. */
    public static final String DUPLICATE_INPUT = "DUPLICATE_INPUT";

    /** The requested cursor is outside the retained event window. */
    public static final String EVENT_GAP = "EVENT_GAP";

    /** The execution of the task failed. */
    public static final String EXECUTION_FAILED = "EXECUTION_FAILED";

    private RuntimeErrorCode() {
    }
}
