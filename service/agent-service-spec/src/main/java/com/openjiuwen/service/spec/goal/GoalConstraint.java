/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.Objects;

/**
 * A condition the user confirmed and that stays in force while the goal is worked on.
 *
 * @param text content of the condition
 * @param source where the condition comes from, for example {@code user}
 * @since 0.1.6
 */
public record GoalConstraint(String text, String source) {

    public GoalConstraint {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("constraint text is required");
        }
        source = Objects.toString(source, "user");
    }
}
