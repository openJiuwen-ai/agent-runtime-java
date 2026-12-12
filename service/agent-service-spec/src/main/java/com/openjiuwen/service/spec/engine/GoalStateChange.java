/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.goal.GoalWaitReason;

/**
 * A change of the state of a goal.
 *
 * @param goalId identifier of the goal
 * @param kind what happened
 * @param description what the goal is about
 * @param waitReason why the goal waits; set when the kind is {@link Kind#WAITING}
 * @param suspendReason why the goal was put aside; set when the kind is {@link Kind#SUSPENDED}
 * @param outcome how the goal ended; set when the kind is {@link Kind#CLOSED}
 * @param closeReason why the goal ended; set when the kind is {@link Kind#CLOSED}
 * @param conclusion what was achieved, in words; set when the kind is {@link Kind#CLOSED}
 * @since 0.1.6
 */
public record GoalStateChange(String goalId, Kind kind, String description, GoalWaitReason waitReason,
        GoalSuspendReason suspendReason, GoalOutcome outcome, GoalCloseReason closeReason, String conclusion) {
    /** What happened to the goal. */
    public enum Kind {
        /** The goal was created. */
        CREATED,
        /** The goal waits for the user or for a remote result. */
        WAITING,
        /** The agent put the goal aside. */
        SUSPENDED,
        /** The goal is worked on again. */
        RESUMED,
        /** The goal ended. */
        CLOSED
    }
}
