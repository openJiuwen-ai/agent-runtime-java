/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-memory heartbeat store preserving insertion order.
 *
 * @since 0.1.6
 */
public class InMemoryHeartbeatJobStore implements HeartbeatJobStore {
    private final Map<String, HeartbeatJob> jobs = new LinkedHashMap<>();

    @Override
    public synchronized List<HeartbeatJob> listJobs() {
        List<HeartbeatJob> result = new ArrayList<>(jobs.size());
        for (HeartbeatJob job : jobs.values()) {
            result.add(job.copy());
        }
        return result;
    }

    @Override
    public synchronized Optional<HeartbeatJob> getJob(String jobId) {
        HeartbeatJob job = jobs.get(jobId);
        return job == null ? Optional.empty() : Optional.of(job.copy());
    }

    @Override
    public synchronized void putJob(HeartbeatJob job) {
        jobs.put(job.getId(), job.copy());
    }

    @Override
    public synchronized boolean deleteJob(String jobId) {
        return jobs.remove(jobId) != null;
    }
}
