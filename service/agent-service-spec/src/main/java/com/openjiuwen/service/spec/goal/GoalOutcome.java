/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * Conclusion recorded when a goal is closed.
 *
 * @since 0.1.6
 */
public enum GoalOutcome {
    /** Every todo of the goal succeeded. */
    ACHIEVED,
    /** Some todos of the goal succeeded and others did not. */
    PARTIAL,
    /** No todo of the goal succeeded. */
    NOT_ACHIEVED
}
