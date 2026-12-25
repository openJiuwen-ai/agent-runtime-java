/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for the existing Python {@code cron_job} table.
 *
 * @since 0.1.5
 */
public interface CronJobRepository {
    /**
     * Lists jobs belonging to a tenant triple.
     *
     * @param tenant tenant identity
     * @return jobs ordered for display
     */
    List<CronJob> listByTenant(CronTenantIdentity tenant);

    /**
     * Lists every job ordered by update time, newest first. Used by the
     * personal edition, whose list also covers jobs owned by a personal IM
     * application rather than only the exact tenant triple.
     *
     * @return all jobs ordered for display
     */
    List<CronJob> listAll();

    /**
     * Finds a job by id.
     *
     * @param jobId job id
     * @return job when present
     */
    Optional<CronJob> findById(String jobId);

    /**
     * Lists all enabled, non-expired jobs for scheduler reload.
     *
     * @return active jobs
     */
    List<CronJob> listActive();

    /**
     * Inserts a job row.
     *
     * @param job job to insert
     * @return true when inserted, false when job_id already exists
     */
    boolean insert(CronJob job);

    /**
     * Updates mutable fields of an existing row.
     *
     * @param job updated job
     * @return true when a row was updated
     */
    boolean update(CronJob job);

    /**
     * Deletes a row by job id.
     *
     * @param jobId job id
     * @return true when a row was deleted
     */
    boolean delete(String jobId);

    /**
     * Atomically claims a periodic run by advancing {@code next_run_at}.
     *
     * @param jobId job id
     * @param fireAtUtc expected current {@code next_run_at} in UTC
     * @param nextRunAtUtc new {@code next_run_at} in UTC
     * @param nowUtc update timestamp in UTC
     * @return true when this replica won the conditional update
     */
    boolean claimPeriodic(String jobId, Instant fireAtUtc, Instant nextRunAtUtc, Instant nowUtc);

    /**
     * Atomically claims a one-shot run by marking it expired and disabled.
     *
     * @param jobId job id
     * @param fireAtUtc expected current {@code next_run_at} in UTC
     * @param nowUtc update timestamp in UTC
     * @return true when this replica won the conditional update
     */
    boolean claimOneshot(String jobId, Instant fireAtUtc, Instant nowUtc);

    /**
     * Updates only {@code next_run_at} and {@code updated_at}.
     *
     * @param jobId job id
     * @param nextRunAtUtc next run in UTC
     * @param nowUtc update timestamp in UTC
     * @return true when a row was updated
     */
    boolean updateNextRunAt(String jobId, Instant nextRunAtUtc, Instant nowUtc);

    /**
     * Updates only the last execution session id stored in {@code data}.
     *
     * @param jobId job id
     * @param sessionId session id
     * @param nowUtc update timestamp in UTC
     * @return true when a row was updated
     */
    boolean updateLastSessionId(String jobId, String sessionId, Instant nowUtc);

    /**
     * Counts enabled non-expired jobs for a tenant triple.
     *
     * @param tenant tenant identity
     * @return active job count
     */
    int countActiveByTenant(CronTenantIdentity tenant);
}
