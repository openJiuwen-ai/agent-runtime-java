/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Authorization execution context of one turn, matching Python {@code AuthorizationExecutionContext}.
 *
 * @param requestId request id of the turn
 * @param sessionId session id
 * @param channelId ingress channel
 * @param agentId agent id
 * @param metadata merged turn metadata, never null
 * @param route authorizer route, null for background or non-Web turns
 * @param userId user id of the turn
 * @since 2026-12-30
 */
public record A4PExecutionData(String requestId, String sessionId, String channelId, String agentId,
        Map<String, Object> metadata, A4PAuthorizerRoute route, String userId) {
    /** Metadata key holding cron context. */
    public static final String CRON_KEY = "cron";

    /** Internal A4P user id used in tokens and uiContext. */
    public static final String INTERNAL_A4P_USER_ID = "jiuwenswarm-local-user";

    public A4PExecutionData {
        requestId = requestId == null ? "" : requestId.strip();
        sessionId = sessionId == null ? "" : sessionId.strip();
        channelId = channelId == null ? "" : channelId.strip();
        agentId = agentId == null ? "" : agentId.strip();
        metadata = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
        userId = userId == null ? "" : userId.strip();
    }

    /**
     * Returns whether this turn is an unattended cron execution.
     *
     * @return whether metadata carries a truthy {@code cron} value
     */
    public boolean isCronExecution() {
        return truthy(metadata.get(CRON_KEY));
    }

    /**
     * Returns whether this turn has an interactive Web authorizer.
     *
     * @return whether interactive Web
     */
    public boolean isInteractiveWeb() {
        return !isCronExecution() && "web".equals(channelId) && route != null;
    }

    /**
     * Returns the cron job id of a cron execution, empty when absent.
     *
     * @return cron job id
     */
    public String cronJobId() {
        Map<String, Object> cron = A4PJson.stringMap(metadata.get(CRON_KEY));
        String jobId = A4PJson.text(cron.get("job_id"));
        if (jobId.isBlank()) {
            jobId = A4PJson.text(cron.get("jobId"));
        }
        return jobId.strip();
    }

    /**
     * Returns the A4P identity agent id, matching Python {@code resolve_a4p_identity}.
     *
     * @param agentName fallback agent name
     * @return agent id
     */
    public String resolvedAgentId(String agentName) {
        String fromMetadata = A4PJson.text(metadata.get("agent_id")).strip();
        if (!fromMetadata.isEmpty()) {
            return fromMetadata;
        }
        String name = agentName == null ? "" : agentName.strip();
        if (name.isEmpty()) {
            name = agentId;
        }
        return name.isEmpty() ? "jiuwenswarm" : name;
    }

    /**
     * Builds the subject id of an agent id, matching Python {@code _agent_subject_id}.
     *
     * @param agentId agent id
     * @return {@code agent:<id>}
     */
    public static String agentSubjectId(String agentId) {
        String value = agentId == null ? "" : agentId.strip();
        return value.startsWith("agent:") ? value : "agent:" + (value.isEmpty() ? "jiuwenswarm" : value);
    }

    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean isFlag) {
            return isFlag;
        }
        if (value instanceof String text) {
            return !text.isBlank();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0D;
        }
        return true;
    }
}
