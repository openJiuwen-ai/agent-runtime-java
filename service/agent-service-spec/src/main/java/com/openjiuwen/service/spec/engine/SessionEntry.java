/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.time.Instant;

/**
 * One entry of the history of a session.
 *
 * <p>The history holds what the user said and what the agent answered in public. It is given to
 * the agent when it decides whether an input starts a new goal or belongs to an existing one.
 *
 * @param time when the entry was recorded
 * @param goalId goal the entry belongs to; {@code null} for a run that has no goal
 * @param isFromUser {@code true} for a user input, {@code false} for an agent answer
 * @param text content of the entry
 * @since 0.1.6
 */
public record SessionEntry(Instant time, String goalId, boolean isFromUser, String text) {

    public SessionEntry {
        if (time == null) {
            throw new IllegalArgumentException("time is required");
        }
    }
}
