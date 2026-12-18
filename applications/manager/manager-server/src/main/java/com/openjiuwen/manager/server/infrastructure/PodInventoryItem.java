/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

/**
 * Port of manager_server/infrastructure/k8s_inventory.py.
 *
 * <p>One pod of a component ({@code @dataclass PodInventoryItem}).
 *
 * @param name pod name
 * @param phase pod phase ({@code Unknown} when missing)
 * @param ready whether the pod is Running and its Ready condition is true
 * @param restarts sum of container restart counts
 * @param startedAt {@code status.startTime} (falls back to {@code metadata.creationTimestamp}), may be null
 * @param cpu current CPU usage (e.g. {@code 120m}), may be null
 * @param memory current memory usage (e.g. {@code 512Mi}), may be null
 * @param cpuLimit summed container CPU limit, may be null
 * @param memoryLimit summed container memory limit, may be null
 * @since 2026-12-18
 */
public record PodInventoryItem(
        String name,
        String phase,
        boolean ready,
        int restarts,
        String startedAt,
        String cpu,
        String memory,
        String cpuLimit,
        String memoryLimit) {
}
