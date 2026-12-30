/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for heartbeat jobs (Python {@code HeartbeatJobStore}).
 *
 * @since 0.1.6
 */
public interface HeartbeatJobStore {
    /**
     * Lists all jobs in stored order.
     *
     * @return jobs
     */
    List<HeartbeatJob> listJobs();

    /**
     * Gets a job by id.
     *
     * @param jobId job id
     * @return job when present
     */
    Optional<HeartbeatJob> getJob(String jobId);

    /**
     * Inserts or replaces a job.
     *
     * @param job job to store
     */
    void putJob(HeartbeatJob job);

    /**
     * Deletes a job.
     *
     * @param jobId job id
     * @return true when removed
     */
    boolean deleteJob(String jobId);
}
