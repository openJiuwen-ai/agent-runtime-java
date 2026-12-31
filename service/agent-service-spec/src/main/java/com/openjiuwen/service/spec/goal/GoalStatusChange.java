/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.time.Instant;

/**
 * One change of the state of a goal.
 *
 * <p>Status changes are the record of how a goal moved from creation to closing. They are the
 * basis of the waiting time and of the history the operations plane shows.
 *
 * @param time when the goal entered the state
 * @param status state the goal entered
 * @since 0.1.6
 */
public record GoalStatusChange(Instant time, GoalStatus status) {

    public GoalStatusChange {
        if (time == null || status == null) {
            throw new IllegalArgumentException("time and status are required");
        }
    }
}
