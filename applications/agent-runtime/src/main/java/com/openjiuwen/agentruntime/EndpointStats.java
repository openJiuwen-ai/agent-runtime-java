/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.TreeMap;

/**
 * Port of agent_runtime/metrics.py (_EndpointStats).
 *
 * <p>Per-endpoint counters, the bounded latency window and the maximum latency. Mutated only under the
 * {@link MetricsRegistry} lock.
 *
 * @since 2026-12-18
 */
final class EndpointStats {
    int total;

    int ok;

    int error;

    final Map<String, Integer> byErrorCode = new TreeMap<>();

    final Deque<Double> durations = new ArrayDeque<>();

    final int maxDurations;

    double durationMsMax;

    /**
     * Creates empty stats.
     *
     * @param maxDurations latency window size (deque maxlen)
     */
    EndpointStats(int maxDurations) {
        this.maxDurations = maxDurations;
    }

    /**
     * Appends a duration, dropping the oldest beyond the window (deque with maxlen).
     *
     * @param durationMs duration in milliseconds
     */
    void addDuration(double durationMs) {
        if (maxDurations <= 0) {
            return;
        }
        if (durations.size() >= maxDurations) {
            durations.pollFirst();
        }
        durations.addLast(durationMs);
    }
}
