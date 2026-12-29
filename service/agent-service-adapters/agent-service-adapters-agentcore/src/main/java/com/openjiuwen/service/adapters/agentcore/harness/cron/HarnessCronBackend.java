/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.cron;

import java.util.List;
import java.util.Map;

/**
 * Backend the AgentServer supplies so the agent's cron tools can manage
 * scheduled tasks. Mirrors Python {@code CronToolBackend} in
 * {@code jiuwenswarm/agents/harness/common/tools/cron/}.
 *
 * <p>This interface keeps agent-core types out of the AgentServer: the adapter
 * wraps it into the agent-core backend when it creates the tools.</p>
 *
 * @since 2026-12-24
 */
public interface HarnessCronBackend {
    /**
     * Lists jobs.
     *
     * @param shouldIncludeDisabled whether disabled jobs are included
     * @return job dicts
     * @throws Exception on backend failure
     */
    List<Map<String, Object>> listJobs(boolean shouldIncludeDisabled) throws Exception;

    /**
     * Gets one job.
     *
     * @param jobId job id
     * @return job dict, or null when it does not exist
     * @throws Exception on backend failure
     */
    Map<String, Object> getJob(String jobId) throws Exception;

    /**
     * Creates a job from agent tool parameters.
     *
     * @param params flat job fields
     * @param context current request context
     * @return created job dict
     * @throws Exception on validation or backend failure
     */
    Map<String, Object> createJob(Map<String, Object> params, HarnessCronContext context) throws Exception;

    /**
     * Updates a job.
     *
     * @param jobId job id
     * @param patch partial fields
     * @param context current request context
     * @return updated job dict
     * @throws Exception on validation or backend failure
     */
    Map<String, Object> updateJob(String jobId, Map<String, Object> patch, HarnessCronContext context)
            throws Exception;

    /**
     * Deletes a job.
     *
     * @param jobId job id
     * @return whether the job existed
     * @throws Exception on backend failure
     */
    boolean deleteJob(String jobId) throws Exception;

    /**
     * Toggles a job.
     *
     * @param jobId job id
     * @param shouldEnable target state
     * @return updated job dict
     * @throws Exception on backend failure
     */
    Map<String, Object> toggleJob(String jobId, boolean shouldEnable) throws Exception;

    /**
     * Previews the next runs of a job.
     *
     * @param jobId job id
     * @param count number of entries
     * @return preview entries
     * @throws Exception on backend failure
     */
    List<Map<String, Object>> previewJob(String jobId, int count) throws Exception;

    /**
     * Runs a job immediately.
     *
     * @param jobId job id
     * @return run id
     * @throws Exception on backend failure
     */
    String runNow(String jobId) throws Exception;

    /**
     * Returns scheduler status for the agent.
     *
     * @return status dict
     * @throws Exception on backend failure
     */
    Map<String, Object> status() throws Exception;

    /**
     * Returns recent runs of a job.
     *
     * @param jobId job id
     * @param limit maximum entries
     * @return run entries
     * @throws Exception on backend failure
     */
    List<Map<String, Object>> getRuns(String jobId, int limit) throws Exception;

    /**
     * Schedules a self-wake message.
     *
     * @param text message text
     * @param context current request context
     * @param mode optional mode
     * @return result dict
     * @throws Exception on backend failure
     */
    Map<String, Object> wake(String text, HarnessCronContext context, String mode) throws Exception;

    /**
     * Lists jobs for the current request context (routing identity of the caller).
     *
     * @param shouldIncludeDisabled whether disabled jobs are included
     * @param context current request context
     * @return job dicts
     * @throws Exception on backend failure
     */
    default List<Map<String, Object>> listJobs(boolean shouldIncludeDisabled, HarnessCronContext context)
            throws Exception {
        return listJobs(shouldIncludeDisabled);
    }

    /**
     * Gets one job in the caller's context.
     *
     * @param jobId job id
     * @param context current request context
     * @return job dict, or null when it does not exist
     * @throws Exception on backend failure
     */
    default Map<String, Object> getJob(String jobId, HarnessCronContext context) throws Exception {
        return getJob(jobId);
    }

    /**
     * Deletes a job in the caller's context.
     *
     * @param jobId job id
     * @param context current request context
     * @return whether the job existed
     * @throws Exception on backend failure
     */
    default boolean deleteJob(String jobId, HarnessCronContext context) throws Exception {
        return deleteJob(jobId);
    }

    /**
     * Toggles a job in the caller's context.
     *
     * @param jobId job id
     * @param shouldEnable target state
     * @param context current request context
     * @return updated job dict
     * @throws Exception on backend failure
     */
    default Map<String, Object> toggleJob(String jobId, boolean shouldEnable, HarnessCronContext context)
            throws Exception {
        return toggleJob(jobId, shouldEnable);
    }

    /**
     * Previews the next runs in the caller's context.
     *
     * @param jobId job id
     * @param count number of entries
     * @param context current request context
     * @return preview entries
     * @throws Exception on backend failure
     */
    default List<Map<String, Object>> previewJob(String jobId, int count, HarnessCronContext context)
            throws Exception {
        return previewJob(jobId, count);
    }

    /**
     * Runs a job immediately in the caller's context.
     *
     * @param jobId job id
     * @param context current request context
     * @return run id
     * @throws Exception on backend failure
     */
    default String runNow(String jobId, HarnessCronContext context) throws Exception {
        return runNow(jobId);
    }

    /**
     * Returns scheduler status for the current request context.
     *
     * @param context current request context
     * @return status dict
     * @throws Exception on backend failure
     */
    default Map<String, Object> status(HarnessCronContext context) throws Exception {
        return status();
    }
}
