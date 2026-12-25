/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Python-compatible {@code cron.job.*} job payload (snake_case wire keys).
 *
 * <p>Explicit {@code @JsonProperty} annotations keep Jackson 2 and Jackson 3
 * wire serialization identical.</p>
 *
 * @param id job id
 * @param name job name
 * @param isEnabled whether the job is enabled
 * @param isExpired whether the job is expired
 * @param cronExpr 5-field or 7-field Python-compatible cron expression
 * @param timezone IANA timezone
 * @param wakeOffsetSeconds wake-up lead time in seconds
 * @param description runtime prompt
 * @param targets delivery channel key
 * @param sessionId creation session id when present
 * @param chatType chat type when present
 * @param mode execution mode
 * @param isDeleteAfterRun delete after one run flag
 * @param timeoutSeconds execution timeout
 * @param projectId project id
 * @param workMode work mode
 * @param lastSessionId last execution session id
 * @param modelName model name
 * @param modelSelection model selection object
 * @param mcp MCP server names
 * @param appId app id
 * @param groupId group identity
 * @param botId bot identity
 * @param userId owner identity
 * @param credentialRef credential reference
 * @param nextRunAt next trigger epoch seconds
 * @param createdAt creation epoch seconds
 * @param updatedAt update epoch seconds
 * @param activeSessionId current execution session id (list only)
 * @since 0.1.5
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CronJobView(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("enabled") Boolean isEnabled,
        @JsonProperty("expired") Boolean isExpired,
        @JsonProperty("cron_expr") String cronExpr,
        @JsonProperty("timezone") String timezone,
        @JsonProperty("wake_offset_seconds") Integer wakeOffsetSeconds,
        @JsonProperty("description") String description,
        @JsonProperty("targets") String targets,
        @JsonProperty("session_id") String sessionId,
        @JsonProperty("chat_type") String chatType,
        @JsonProperty("mode") String mode,
        @JsonProperty("delete_after_run") Boolean isDeleteAfterRun,
        @JsonProperty("timeout_seconds") Integer timeoutSeconds,
        @JsonProperty("project_id") String projectId,
        @JsonProperty("work_mode") String workMode,
        @JsonProperty("last_session_id") String lastSessionId,
        @JsonProperty("model_name") String modelName,
        @JsonProperty("model_selection") Map<String, Object> modelSelection,
        @JsonProperty("mcp") List<String> mcp,
        @JsonProperty("app_id") String appId,
        @JsonProperty("group_id") String groupId,
        @JsonProperty("bot_id") String botId,
        @JsonProperty("user_id") String userId,
        @JsonProperty("credential_ref") String credentialRef,
        @JsonProperty("next_run_at") Double nextRunAt,
        @JsonProperty("created_at") Double createdAt,
        @JsonProperty("updated_at") Double updatedAt,
        @JsonProperty("active_session_id") String activeSessionId) {

    /**
     * Returns the enabled flag using the legacy accessor name.
     *
     * @return enabled flag
     */
    @JsonIgnore
    public Boolean enabled() {
        return isEnabled;
    }

    /**
     * Returns the expired flag using the legacy accessor name.
     *
     * @return expired flag
     */
    @JsonIgnore
    public Boolean expired() {
        return isExpired;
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

    /**
     * Builds a wire view from a domain job.
     *
     * @param job domain job
     * @param activeSessionId optional active session id
     * @return wire view
     */
    public static CronJobView from(CronJob job, String activeSessionId) {
        return from(job, activeSessionId, CronJobService.canonicalStoredMode(job.getMode()));
    }

    /**
     * Builds a wire view from a domain job with an explicit mode value, used by create responses that
     * echo the raw default mode before it is canonicalized on reads.
     *
     * @param job domain job
     * @param activeSessionId optional active session id
     * @param mode mode value to expose
     * @return wire view
     */
    static CronJobView from(CronJob job, String activeSessionId, String mode) {
        Map<String, Object> selection = null;
        Object rawSelection = job.getData().get(CronJob.DATA_MODEL_SELECTION);
        if (rawSelection instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            selection = typed;
        }
        List<String> mcp = job.dataStringList(CronJob.DATA_MCP);
        String modelName = job.dataString(CronJob.DATA_MODEL_NAME);
        String appId = job.dataString(CronJob.DATA_APP_ID);
        String lastSessionId = job.dataString(CronJob.DATA_LAST_SESSION_ID);
        String credentialRef = job.dataString(CronJob.DATA_CREDENTIAL_REF);
        return new CronJobView(
                job.getId(),
                job.getName(),
                job.isEnabled(),
                job.isExpired(),
                job.getCronExpr(),
                job.getTimezone(),
                job.getWakeOffsetSeconds(),
                job.getDescription(),
                job.getTargets(),
                job.getSessionId(),
                job.getChatType(),
                mode,
                job.isDeleteAfterRun() ? Boolean.TRUE : null,
                job.dataInteger(CronJob.DATA_TIMEOUT_SECONDS),
                job.projectId(),
                job.workMode(),
                lastSessionId,
                modelName,
                selection,
                mcp.isEmpty() ? null : mcp,
                appId,
                job.getGroupId(),
                job.getBotId(),
                job.getUserId(),
                credentialRef,
                epochSeconds(job.getNextRunAt()),
                epochSeconds(job.getCreatedAt()),
                epochSeconds(job.getUpdatedAt()),
                activeSessionId);
    }

    private static Double epochSeconds(java.time.Instant instant) {
        Double result = null;
        if (instant != null) {
            result = Double.valueOf(instant.toEpochMilli() / 1000.0);
        }
        return result;
    }
}
