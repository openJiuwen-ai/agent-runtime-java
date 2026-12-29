/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Create request body for {@code POST /api/v1/cron/jobs} (snake_case keys).
 *
 * <p>Explicit {@code @JsonProperty} annotations keep Jackson 2 and Jackson 3
 * wire compatibility identical.</p>
 *
 * @param id optional caller-provided job id
 * @param name job name
 * @param cronExpr 5-field or 7-field Python-compatible cron expression
 * @param timezone IANA timezone
 * @param description runtime prompt
 * @param isEnabled initial enabled flag
 * @param targets delivery channel
 * @param sessionId optional session binding
 * @param chatType optional chat type
 * @param appId optional application id
 * @param mode execution mode
 * @param wakeOffsetSeconds wake-up lead time
 * @param isDeleteAfterRun delete-after-run flag
 * @param timeoutSeconds execution timeout
 * @param modelName model name
 * @param modelSelection model selection object
 * @param mcp MCP server names
 * @param projectId project id
 * @param projectDir project directory
 * @param workMode work mode
 * @param groupId optional body tenant identity
 * @param botId optional body tenant identity
 * @param userId optional body tenant identity
 * @since 0.1.5
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CronJobCreateRequest(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("cron_expr") String cronExpr,
        @JsonProperty("timezone") String timezone,
        @JsonProperty("description") String description,
        @JsonProperty("enabled") Boolean isEnabled,
        @JsonProperty("targets") String targets,
        @JsonProperty("session_id") String sessionId,
        @JsonProperty("chat_type") String chatType,
        @JsonProperty("app_id") String appId,
        @JsonProperty("mode") String mode,
        @JsonProperty("wake_offset_seconds") Integer wakeOffsetSeconds,
        @JsonProperty("delete_after_run") Boolean isDeleteAfterRun,
        @JsonProperty("timeout_seconds") Integer timeoutSeconds,
        @JsonProperty("model_name") String modelName,
        @JsonProperty("model_selection") Map<String, Object> modelSelection,
        @JsonProperty("mcp") List<String> mcp,
        @JsonProperty("project_id") String projectId,
        @JsonProperty("project_dir") String projectDir,
        @JsonProperty("work_mode") String workMode,
        @JsonProperty("group_id") String groupId,
        @JsonProperty("bot_id") String botId,
        @JsonProperty("user_id") String userId) {

    /**
     * Returns the initial enabled flag using the legacy accessor name.
     *
     * @return initial enabled flag
     */
    @JsonIgnore
    public Boolean enabled() {
        return isEnabled;
    }

    /**
     * Returns the delete-after-run flag using the legacy accessor name.
     *
     * @return delete-after-run flag
     */
    @JsonIgnore
    public Boolean deleteAfterRun() {
        return isDeleteAfterRun;
    }
}
