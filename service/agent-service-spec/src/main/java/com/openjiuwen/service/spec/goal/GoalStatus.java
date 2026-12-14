/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * State of a goal.
 *
 * <p>A goal is created in {@link #ACTIVE}. It waits when it needs something from outside, is
 * suspended when the agent puts it aside, and is closed when it is finished.
 *
 * @since 0.1.6
 */
public enum GoalStatus {
    /** The goal is being worked on. */
    ACTIVE,
    /** The goal waits for a user answer or a remote result. */
    WAITING,
    /** The agent put the goal aside; it can be resumed later. */
    SUSPENDED,
    /** The goal is finished and is no longer worked on. */
    CLOSED;

    /**
     * Whether the state is final.
     *
     * @return {@code true} only for {@link #CLOSED}
     */
    public boolean isFinal() {
        return this == CLOSED;
    }
}
