/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.heartbeat;

import com.openjiuwen.service.adapters.agentcore.harness.heartbeat.HarnessHeartbeatBackend;
import com.openjiuwen.service.adapters.agentcore.harness.heartbeat.HarnessHeartbeatContext;
import com.openjiuwen.service.heartbeat.HeartbeatException;
import com.openjiuwen.service.heartbeat.HeartbeatJobService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Serves the agent's heartbeat tools from the in-process heartbeat job service.
 *
 * <p>The agent talks to the heartbeat jobs through {@link HarnessHeartbeatBackend}; this
 * implementation forwards each action to {@link HeartbeatJobService}, the same service the
 * gateway dispatcher calls, so tools and UI share validation, storage and scheduling. It
 * mirrors the {@code handle_operation} of Python's heartbeat runtime for the
 * {@code source="agent_tool"} path: the job listing keeps the controller's full result
 * ({@code jobs}, {@code active_count}, {@code active_limit}, {@code can_create}) and
 * {@code all_visible} is always refused; create forces the channel and session of the
 * request context and stamps the job with {@code agent_tool}; get, create, update and
 * toggle wrap the job as {@code {"job": ...}} like the Python runtime does.</p>
 *
 * @since 2026-12-31
 */
public class AgentServerHeartbeatToolBackend implements HarnessHeartbeatBackend {
    private static final String SCOPE_ALL_VISIBLE = "all_visible";

    private final HeartbeatJobService service;

    /**
     * Creates the backend.
     *
     * @param service heartbeat job service of this AgentServer
     */
    public AgentServerHeartbeatToolBackend(HeartbeatJobService service) {
        this.service = service;
    }

    @Override
    public Map<String, Object> listJobs(String scope, HarnessHeartbeatContext context) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("scope", scope);
        // Python's runtime layer always passes allow_all_visible=False on the tool path.
        return service.listJobs(params, context.sessionId(), false);
    }

    @Override
    public Map<String, Object> getJob(String jobId, HarnessHeartbeatContext context) {
        Map<String, Object> job = service.getJob(jobId, context.sessionId());
        if (job == null) {
            // Python's runtime layer raises KeyError("job not found") when the controller returns None.
            throw HeartbeatException.notFound("job not found");
        }
        return wrapJob(job);
    }

    @Override
    public Map<String, Object> createJob(Map<String, Object> fields, HarnessHeartbeatContext context) {
        Map<String, Object> create = new LinkedHashMap<>(fields);
        // Python's runtime layer overrides these three keys with the values of the request context.
        create.put("channel_id", context.channelId());
        create.put("session_id", context.sessionId());
        create.put("source", "agent_tool");
        Map<String, Object> identityMetadata = new LinkedHashMap<>();
        identityMetadata.put("user_id", context.userId());
        identityMetadata.put("channel_id", context.channelId());
        return wrapJob(service.createJob(create, identityMetadata));
    }

    @Override
    public Map<String, Object> updateJob(String jobId, Map<String, Object> patch, HarnessHeartbeatContext context) {
        return wrapJob(service.updateJob(jobId, patch, context.sessionId()));
    }

    @Override
    public Map<String, Object> deleteJob(String jobId, HarnessHeartbeatContext context) {
        return service.deleteJob(jobId, context.sessionId());
    }

    @Override
    public Map<String, Object> toggleJob(String jobId, Boolean isEnabled, HarnessHeartbeatContext context) {
        return wrapJob(service.toggleJob(jobId, isEnabled, context.sessionId()));
    }

    @Override
    public Map<String, Object> previewJob(String jobId, int count, HarnessHeartbeatContext context) {
        return service.previewJob(jobId, count, context.sessionId());
    }

    @Override
    public Map<String, Object> runNow(String jobId, boolean shouldReschedule, HarnessHeartbeatContext context) {
        return service.runNow(jobId, shouldReschedule, context.sessionId());
    }

    @Override
    public Map<String, Object> cancelRun(String jobId, boolean shouldPauseSchedule, HarnessHeartbeatContext context) {
        return service.cancelRun(jobId, shouldPauseSchedule, context.sessionId());
    }

    private static Map<String, Object> wrapJob(Map<String, Object> job) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("job", job);
        return result;
    }
}
