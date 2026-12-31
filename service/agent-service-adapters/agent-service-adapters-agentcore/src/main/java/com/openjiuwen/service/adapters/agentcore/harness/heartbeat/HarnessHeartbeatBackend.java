/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.heartbeat;

import java.util.Map;

/**
 * Backend the AgentServer supplies so the agent's heartbeat tools can reach the
 * local heartbeat job service. Mirrors the {@code HeartbeatJobService} protocol
 * Python's {@code HeartbeatRuntimeBridge} talks to in
 * {@code jiuwenswarm/agents/harness/code/rails/heartbeat/tools.py}.
 *
 * <p>This interface keeps the heartbeat module out of the adapter: the server
 * implements it on top of {@code HeartbeatJobService} and the adapter only
 * builds the tool cards around it.</p>
 *
 * @since 2026-12-31
 */
public interface HarnessHeartbeatBackend {
    /**
     * Lists the heartbeat jobs visible to the caller.
     *
     * @param scope {@code current} or {@code all_visible}; {@code all_visible} is rejected on the tool path
     * @param context current request context
     * @return {@code jobs}, {@code active_count}, {@code active_limit} and {@code can_create}
     */
    Map<String, Object> listJobs(String scope, HarnessHeartbeatContext context);

    /**
     * Returns one heartbeat job of the current session.
     *
     * @param jobId job id
     * @param context current request context
     * @return {@code job} and its fields
     */
    Map<String, Object> getJob(String jobId, HarnessHeartbeatContext context);

    /**
     * Creates a heartbeat job bound to the session of the request.
     *
     * @param fields create fields; the service keeps only its known ones
     * @param context current request context
     * @return {@code job} and its fields
     */
    Map<String, Object> createJob(Map<String, Object> fields, HarnessHeartbeatContext context);

    /**
     * Updates a heartbeat job with the given patch.
     *
     * @param jobId job id
     * @param patch fields to update
     * @param context current request context
     * @return {@code job} and its fields
     */
    Map<String, Object> updateJob(String jobId, Map<String, Object> patch, HarnessHeartbeatContext context);

    /**
     * Deletes a heartbeat job of the current session.
     *
     * @param jobId job id
     * @param context current request context
     * @return {@code deleted} and a boolean
     */
    Map<String, Object> deleteJob(String jobId, HarnessHeartbeatContext context);

    /**
     * Enables or disables a heartbeat job.
     *
     * @param jobId job id
     * @param isEnabled strict boolean
     * @param context current request context
     * @return {@code job} and its fields
     */
    Map<String, Object> toggleJob(String jobId, Boolean isEnabled, HarnessHeartbeatContext context);

    /**
     * Previews the next trigger times of a heartbeat job.
     *
     * @param jobId job id
     * @param count requested count
     * @param context current request context
     * @return {@code next} and the trigger times
     */
    Map<String, Object> previewJob(String jobId, int count, HarnessHeartbeatContext context);

    /**
     * Runs a heartbeat job now.
     *
     * @param jobId job id
     * @param shouldReschedule whether to reschedule the next run
     * @param context current request context
     * @return run result
     */
    Map<String, Object> runNow(String jobId, boolean shouldReschedule, HarnessHeartbeatContext context);

    /**
     * Cancels only the current heartbeat run.
     *
     * @param jobId job id
     * @param shouldPauseSchedule whether to pause future scheduling
     * @param context current request context
     * @return cancel result
     */
    Map<String, Object> cancelRun(String jobId, boolean shouldPauseSchedule, HarnessHeartbeatContext context);
}
