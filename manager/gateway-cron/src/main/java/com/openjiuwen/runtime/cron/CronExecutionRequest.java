/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Execution request handed to the AgentServer adapter for one cron run.
 *
 * @param runId {@code jobId:pushEpochSeconds}
 * @param jobId cron job id
 * @param tenant tenant identity
 * @param jobName job name
 * @param prompt runtime prompt (job description)
 * @param mode execution mode
 * @param projectId project id
 * @param workMode work mode
 * @param modelName model name
 * @param modelSelection model selection
 * @param mcp MCP server names
 * @param targets delivery channel
 * @param timeoutSeconds execution timeout
 * @param fireAt scheduled push time
 * @param pushAt scheduled result push time
 * @param isManual whether triggered by run_now
 * @param appId application id
 * @param timezone job timezone
 * @param credentialRef optional login-model credential reference
 * @since 0.1.5
 */
public record CronExecutionRequest(
        String runId,
        String jobId,
        CronTenantIdentity tenant,
        String jobName,
        String prompt,
        String mode,
        String projectId,
        String workMode,
        String modelName,
        Map<String, Object> modelSelection,
        List<String> mcp,
        String targets,
        int timeoutSeconds,
        Instant fireAt,
        Instant pushAt,
        boolean isManual,
        String appId,
        String timezone,
        String credentialRef) {

    /**
     * Returns whether the run was triggered by run_now.
     *
     * @return true for manual runs
     */
    public boolean manual() {
        return isManual;
    }

    /**
     * Backward-compatible constructor without app id and timezone.
     *
     * @param runId run id
     * @param jobId job id
     * @param tenant tenant identity
     * @param jobName job name
     * @param prompt prompt
     * @param mode mode
     * @param projectId project id
     * @param workMode work mode
     * @param modelName model name
     * @param modelSelection model selection
     * @param mcp MCP names
     * @param targets targets
     * @param timeoutSeconds timeout
     * @param fireAt fire time
     * @param pushAt push time
     * @param isManual run_now flag
     */
    public CronExecutionRequest(String runId, String jobId, CronTenantIdentity tenant, String jobName,
            String prompt, String mode, String projectId, String workMode, String modelName,
            Map<String, Object> modelSelection, List<String> mcp, String targets, int timeoutSeconds,
            Instant fireAt, Instant pushAt, boolean isManual) {
        this(runId, jobId, tenant, jobName, prompt, mode, projectId, workMode, modelName,
                modelSelection, mcp, targets, timeoutSeconds, fireAt, pushAt, isManual, null, "Asia/Shanghai", null);
    }

    /**
     * Backward-compatible constructor without credential reference.
     *
     * @param runId run id
     * @param jobId job id
     * @param tenant tenant identity
     * @param jobName job name
     * @param prompt prompt
     * @param mode mode
     * @param projectId project id
     * @param workMode work mode
     * @param modelName model name
     * @param modelSelection model selection
     * @param mcp MCP names
     * @param targets targets
     * @param timeoutSeconds timeout
     * @param fireAt fire time
     * @param pushAt push time
     * @param isManual run_now flag
     * @param appId app id
     * @param timezone timezone
     */
    public CronExecutionRequest(String runId, String jobId, CronTenantIdentity tenant, String jobName,
            String prompt, String mode, String projectId, String workMode, String modelName,
            Map<String, Object> modelSelection, List<String> mcp, String targets, int timeoutSeconds,
            Instant fireAt, Instant pushAt, boolean isManual, String appId, String timezone) {
        this(runId, jobId, tenant, jobName, prompt, mode, projectId, workMode, modelName,
                modelSelection, mcp, targets, timeoutSeconds, fireAt, pushAt, isManual, appId, timezone, null);
    }
}
