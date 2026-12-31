/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * Why an agent put a goal aside.
 *
 * @since 0.1.6
 */
public enum GoalSuspendReason {
    /** The user asked to pause the goal. */
    USER_PAUSED,
    /** The user changed what the goal is about, so the plan has to be made again. */
    REQUEST_CHANGED
}
