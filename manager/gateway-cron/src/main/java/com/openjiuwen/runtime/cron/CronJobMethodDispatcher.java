/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Gateway WebSocket-facing {@code cron.job.*} dispatcher translating the
 * Python web handler envelope {@code {ok, payload/error, code}}.
 *
 * @since 0.1.6
 */
public class CronJobMethodDispatcher {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final CronJobService service;
    private final boolean enterprise;

    /**
     * Creates the dispatcher with the enterprise identity rules.
     *
     * @param service cron job service
     */
    public CronJobMethodDispatcher(CronJobService service) {
        this(service, true);
    }

    /**
     * Creates the dispatcher.
     *
     * @param service cron job service
     * @param enterprise true to require the tenant triple, false for the personal edition
     */
    public CronJobMethodDispatcher(CronJobService service, boolean enterprise) {
        this.service = service;
        this.enterprise = enterprise;
    }

    /**
     * Dispatches one cron.job.* request.
     *
     * @param method RPC method name
     * @param params request params
     * @param connectionSessionId connection session id
     * @param connectionUserId connection user id
     * @return response body with ok/payload or ok/error/code
     */
    public Map<String, Object> handle(String method, Map<String, Object> params, String connectionSessionId,
            String connectionUserId) {
        Map<String, Object> safe = params == null ? Map.of() : params;
        try {
            Object payload = dispatch(method, safe, connectionSessionId, connectionUserId);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("payload", payload);
            return response;
        } catch (CronApiException exception) {
            return error(exception.getCode(), exception.getMessage());
        } catch (CronPersistenceException exception) {
            return error("INTERNAL_ERROR", "cron persistence unavailable");
        } catch (IllegalArgumentException exception) {
            return error("BAD_REQUEST", exception.getMessage());
        }
    }

    private Object dispatch(String method, Map<String, Object> params, String connectionSessionId,
            String connectionUserId) {
        if (method == null) {
            throw CronApiException.badRequest("method is required");
        }
        return switch (method) {
            case "cron.job.list" -> {
                CronTenantIdentity identity = identity(params, connectionUserId);
                String projectId = params.containsKey("project_id")
                        ? String.valueOf(params.getOrDefault("project_id", "")) : null;
                yield Map.of("jobs", service.list(identity, projectId, personalAppIds(params)));
            }
            case "cron.job.meta" -> service.meta();
            case "cron.job.get" -> {
                String jobId = requireId(params);
                yield Map.of("job", service.get(identity(params, connectionUserId), jobId));
            }
            case "cron.job.create" -> {
                Map<String, Object> create = new LinkedHashMap<>(params);
                if (connectionSessionId != null && !connectionSessionId.isBlank()) {
                    create.put("session_id", connectionSessionId);
                }
                CronTenantIdentity identity = identity(create, connectionUserId);
                CronJobCreateRequest request = MAPPER.convertValue(create, CronJobCreateRequest.class);
                yield Map.of("job", service.create(identity, request));
            }
            case "cron.job.update" -> {
                String jobId = requireId(params);
                Object rawPatch = params.get("patch");
                if (!(rawPatch instanceof Map<?, ?> patchMap)) {
                    throw CronApiException.badRequest("patch must be object");
                }
                Map<String, Object> patch = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : patchMap.entrySet()) {
                    if (entry.getKey() != null) {
                        patch.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                yield Map.of("job", service.update(identity(params, connectionUserId), jobId, patch));
            }
            case "cron.job.delete" -> {
                String jobId = requireId(params);
                Object deleteSessions = params.get("delete_sessions");
                boolean cascade = !(deleteSessions instanceof Boolean flag) || flag;
                service.delete(identity(params, connectionUserId), jobId, cascade);
                yield Map.of("deleted", true);
            }
            case "cron.job.toggle" -> {
                String jobId = requireId(params);
                CronTenantIdentity identity = identity(params, connectionUserId);
                Object enabled = params.get("enabled");
                if (!(enabled instanceof Boolean flag)) {
                    throw CronApiException.badRequest("enabled must be boolean");
                }
                yield Map.of("job", service.toggle(identity, jobId, flag));
            }
            case "cron.job.preview" -> {
                String jobId = requireId(params);
                CronTenantIdentity identity = identity(params, connectionUserId);
                int count = 5;
                Object rawCount = params.get("count");
                if (rawCount instanceof Number number) {
                    count = number.intValue();
                } else if (rawCount instanceof String text && !text.isBlank()) {
                    try {
                        count = Integer.parseInt(text.trim());
                    } catch (NumberFormatException exception) {
                        throw CronApiException.badRequest("count must be int");
                    }
                }
                yield Map.of("next", service.preview(identity, jobId, count));
            }
            case "cron.job.run_now" -> {
                String jobId = requireId(params);
                yield service.runNow(identity(params, connectionUserId), jobId);
            }
            case "cron.job.stop_runs" -> {
                // Internal: stop the active runs of one job (used when a project is hidden).
                service.stopRuns(requireId(params));
                yield Map.of("stopped", true);
            }
            case "cron.job.permission_resumed" -> {
                // Internal counterpart of Python mark_permission_resume_succeeded: the gateway
                // reports that the user's approval turn on the execution session has finished.
                service.markPermissionResumed(str(params.get("session_id")));
                yield Map.of("ok", true);
            }
            default -> throw CronApiException.badRequest("unknown cron method: " + method);
        };
    }

    private static String requireId(Map<String, Object> params) {
        Object raw = params.get("id");
        String id = raw == null ? "" : String.valueOf(raw).trim();
        if (id.isEmpty()) {
            throw CronApiException.badRequest("id is required");
        }
        return id;
    }

    private static java.util.List<String> personalAppIds(Map<String, Object> params) {
        Object raw = params.get("personal_app_ids");
        if (!(raw instanceof java.util.Collection<?> values)) {
            return java.util.List.of();
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (Object value : values) {
            if (value != null && !String.valueOf(value).isBlank()) {
                ids.add(String.valueOf(value).trim());
            }
        }
        return ids;
    }

    private CronTenantIdentity identity(Map<String, Object> params, String connectionUserId) {
        String group = str(params.get("group_id"));
        String bot = str(params.get("bot_id"));
        String user = str(params.get("user_id"));
        if (user.isBlank() && connectionUserId != null && !connectionUserId.isBlank()) {
            user = connectionUserId;
        }
        return enterprise ? CronTenantIdentity.require(group, bot, user)
                : CronTenantIdentity.personal(group, bot, user);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", false);
        response.put("error", message == null ? "request failed" : message);
        response.put("code", code == null ? "INTERNAL_ERROR" : code);
        return response;
    }
}
