/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Process-local registry of A4P authorization execution contexts and authorization attempts, matching
 * Python {@code AuthorizationExecutionContextStore}.
 *
 * @since 2026-12-30
 */
public final class A4PExecutionRegistry {
    /** Attempt status: no authorization requested. */
    public static final String STATUS_NOT_REQUESTED = "not_requested";

    /** Attempt status: waiting for the user. */
    public static final String STATUS_PENDING = "pending";

    /** Attempt status: approved. */
    public static final String STATUS_APPROVED = "approved";

    /** Attempt status: rejected. */
    public static final String STATUS_REJECTED = "rejected";

    /** Attempt status: failed. */
    public static final String STATUS_FAILED = "failed";

    private final ConcurrentMap<String, A4PExecutionData> contexts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Attempt> attempts = new ConcurrentHashMap<>();

    /**
     * Authorization attempt of one session.
     *
     * @param requestId request id
     * @param status one of the STATUS constants
     * @param error failure text
     */
    public record Attempt(String requestId, String status, String error) {
    }

    /**
     * Inputs used to build execution data of a turn.
     *
     * @param requestId request id
     * @param sessionId session id
     * @param channelId ingress channel
     * @param agentId agent id
     * @param userId user id
     * @param rawMetadata envelope metadata
     * @param params request params
     * @param method RPC method name
     */
    public record TurnInput(String requestId, String sessionId, String channelId, String agentId, String userId,
            Map<String, Object> rawMetadata, Map<String, Object> params, String method) {
    }

    /**
     * Activates a turn context; an existing context of the same session wins, as in Python.
     *
     * @param context execution context
     * @return the active context, empty when the context is null
     */
    public Optional<A4PExecutionData> activate(A4PExecutionData context) {
        if (context == null) {
            return Optional.empty();
        }
        A4PExecutionData existing = contexts.putIfAbsent(context.sessionId(), context);
        if (existing != null) {
            return Optional.of(existing);
        }
        attempts.put(context.sessionId(),
                new Attempt(context.requestId(), STATUS_NOT_REQUESTED, ""));
        return Optional.of(context);
    }

    /**
     * Returns the context of a session.
     *
     * @param sessionId session id
     * @return context when present
     */
    public Optional<A4PExecutionData> get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(contexts.get(sessionId.strip()));
    }

    /**
     * Finds a context by request id, optionally narrowed by session and user.
     *
     * @param requestId request id
     * @param sessionId optional session filter
     * @param userId optional user filter
     * @return unique matching context, empty when none or ambiguous
     */
    public Optional<A4PExecutionData> getByRequestId(String requestId, String sessionId, String userId) {
        String rid = requestId == null ? "" : requestId.strip();
        if (rid.isEmpty()) {
            return Optional.empty();
        }
        String expectedSession = sessionId == null ? "" : sessionId.strip();
        String expectedUser = userId == null ? "" : userId.strip();
        A4PExecutionData match = null;
        int count = 0;
        for (A4PExecutionData context : contexts.values()) {
            if (!rid.equals(context.requestId())) {
                continue;
            }
            if (!expectedSession.isEmpty() && !expectedSession.equals(context.sessionId())) {
                continue;
            }
            if (!expectedUser.isEmpty() && !context.userId().isEmpty()
                    && !expectedUser.equals(context.userId())) {
                continue;
            }
            match = context;
            count++;
        }
        return count == 1 ? Optional.ofNullable(match) : Optional.empty();
    }

    /**
     * Releases a session context when its request id still matches.
     *
     * @param sessionId session id
     * @param requestId request id
     */
    public void release(String sessionId, String requestId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.strip();
        A4PExecutionData current = contexts.get(sid);
        if (current == null || !current.requestId().equals(requestId == null ? "" : requestId.strip())) {
            return;
        }
        contexts.remove(sid, current);
        Attempt attempt = attempts.get(sid);
        if (attempt != null && attempt.requestId().equals(current.requestId())) {
            attempts.remove(sid, attempt);
        }
    }

    /**
     * Records the authorization attempt state of a session.
     *
     * @param sessionId session id
     * @param requestId request id
     * @param status attempt status
     * @param error failure text
     */
    public void setAttempt(String sessionId, String requestId, String status, String error) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        attempts.put(sessionId.strip(), new Attempt(requestId == null ? "" : requestId.strip(), status,
                error == null ? "" : error));
    }

    /**
     * Returns the authorization attempt of a session.
     *
     * @param sessionId session id
     * @return attempt when present
     */
    public Optional<Attempt> getAttempt(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(attempts.get(sessionId.strip()));
    }

    /**
     * Removes every context and attempt, for shutdown or tests.
     */
    public void clear() {
        contexts.clear();
        attempts.clear();
    }

    /**
     * Builds an execution data from raw turn metadata and params.
     *
     * @param input turn inputs
     * @return execution data
     */
    public static A4PExecutionData build(TurnInput input) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (input.rawMetadata() != null) {
            metadata.putAll(input.rawMetadata());
        }
        Map<String, Object> safeParams = input.params() == null ? Map.of() : input.params();
        metadata = mergeCronMetadata(metadata, safeParams, input.requestId());
        String channel = input.channelId() == null ? "" : input.channelId().strip();
        String sid = input.sessionId() == null ? "" : input.sessionId().strip();
        String reqMethod = input.method() == null ? "" : input.method().strip();
        boolean isBackground = isTruthy(metadata.get(A4PExecutionData.CRON_KEY))
                || "command.goal".equals(reqMethod) || "proactive.tick".equals(reqMethod)
                || Boolean.TRUE.equals(safeParams.get("attach_goal"));
        A4PAuthorizerRoute route = null;
        if ("web".equals(channel) && !sid.isEmpty() && !isBackground) {
            String mode = "";
            String id = "";
            Object agentRef = metadata.get("agent_ref");
            if (agentRef instanceof Map<?, ?> ref && (ref.containsKey("mode") || ref.containsKey("id"))) {
                mode = A4PJson.text(ref.get("mode")).strip();
                id = A4PJson.text(ref.get("id")).strip();
            } else {
                mode = A4PJson.text(metadata.get("mode")).strip();
                if (mode.isEmpty()) {
                    mode = A4PJson.text(safeParams.get("mode")).strip();
                }
                if (mode.isEmpty()) {
                    mode = "agent";
                }
                id = "default";
            }
            String wsId = A4PJson.text(metadata.get("ws_id")).strip();
            String appId = metadata.containsKey("app_id")
                    ? A4PJson.text(metadata.get("app_id")).strip() : "default";
            route = new A4PAuthorizerRoute(sid, appId, mode, id, wsId);
        }
        return new A4PExecutionData(input.requestId(), sid, channel, input.agentId(), metadata, route,
                input.userId());
    }

    /**
     * Merges cron metadata from {@code metadata.cron}, {@code params.cron}, {@code cron_id} and the request
     * id, matching Python {@code _merge_cron_metadata}.
     *
     * @param rawMetadata raw metadata
     * @param params request params
     * @param requestId request id
     * @return merged metadata copy
     */
    public static Map<String, Object> mergeCronMetadata(Map<String, Object> rawMetadata,
            Map<String, Object> params, String requestId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (rawMetadata != null) {
            merged.putAll(rawMetadata);
        }
        Map<String, Object> cron = A4PJson.stringMap(merged.get(A4PExecutionData.CRON_KEY));
        if (params != null) {
            Map<String, Object> paramsCron = A4PJson.stringMap(params.get(A4PExecutionData.CRON_KEY));
            for (Map.Entry<String, Object> entry : paramsCron.entrySet()) {
                cron.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }
        String cronId = A4PJson.text(cron.get("job_id")).strip();
        if (cronId.isEmpty()) {
            cronId = A4PJson.text(cron.get("jobId")).strip();
        }
        if (cronId.isEmpty() && params != null) {
            cronId = A4PJson.text(params.get("cron_id")).strip();
        }
        if (cronId.isEmpty()) {
            cronId = A4PJson.text(merged.get("cron_id")).strip();
        }
        if (cronId.isEmpty()) {
            cronId = cronIdFromRequestId(requestId);
        }
        if (!cronId.isEmpty()) {
            cron.put("job_id", cronId);
            merged.put(A4PExecutionData.CRON_KEY, cron);
        }
        return merged;
    }

    private static String cronIdFromRequestId(String requestId) {
        String rid = requestId == null ? "" : requestId.strip();
        if (!rid.startsWith("cron-")) {
            return "";
        }
        String body = rid.substring("cron-".length());
        if (body.startsWith("session-create-")) {
            body = body.substring("session-create-".length());
        }
        int index = body.lastIndexOf(':');
        if (index <= 0 || index >= body.length() - 1) {
            return "";
        }
        String ts = body.substring(index + 1);
        String jobPart = body.substring(0, index).strip();
        if (jobPart.isEmpty() || !ts.chars().allMatch(Character::isDigit)) {
            return "";
        }
        return jobPart;
    }

    private static boolean isTruthy(Object value) {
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
        if (value instanceof java.util.List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }
}
