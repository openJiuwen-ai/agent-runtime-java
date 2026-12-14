/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.time.Duration;

/**
 * Statistics over the goals that match a query.
 *
 * <p>Every figure is computed over closed goals only. A goal counts as achieved when its outcome
 * is {@link GoalOutcome#ACHIEVED} or {@link GoalOutcome#PARTIAL}.
 *
 * @param total number of matching goals
 * @param closed number of matching goals that are closed
 * @param achieved number of closed goals with outcome achieved or partially achieved
 * @param notAchieved number of closed goals with outcome not achieved
 * @param achievementRate achieved divided by closed; {@link Double#NaN} when no goal is closed
 * @param averageHandlingTime average time from creation to closing; {@code null} when no goal is
 *     closed
 * @param averageWaitingTime average time the closed goals spent waiting; {@code null} when no
 *     goal is closed
 * @since 0.1.6
 */
public record GoalStatistics(long total, long closed, long achieved, long notAchieved, double achievementRate,
        Duration averageHandlingTime, Duration averageWaitingTime) {

    public GoalStatistics {
        if (total < 0 || closed < 0 || achieved < 0 || notAchieved < 0) {
            throw new IllegalArgumentException("counts must not be negative");
        }
    }
}
