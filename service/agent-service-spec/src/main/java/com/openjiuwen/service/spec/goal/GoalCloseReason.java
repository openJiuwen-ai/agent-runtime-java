/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * Why a goal was closed.
 *
 * @since 0.1.6
 */
public enum GoalCloseReason {
    /** The goal finished its work. */
    COMPLETED,
    /** The user cancelled the goal. */
    CANCELLED,
    /** The goal could not continue. */
    CANNOT_CONTINUE
}
