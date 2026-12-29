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
    private final boolean isEnterprise;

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
     * @param isEnterprise true to require the tenant triple, false for the personal edition
     */
    public CronJobMethodDispatcher(CronJobService service, boolean isEnterprise) {
        this.service = service;
        this.isEnterprise = isEnterprise;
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
            case "cron.job.list" -> listJobs(params, connectionUserId);
            case "cron.job.meta" -> service.meta();
            case "cron.job.get" -> getJob(params, connectionUserId);
            case "cron.job.create" -> createJob(params, connectionSessionId, connectionUserId);
            case "cron.job.update" -> updateJob(params, connectionUserId);
            case "cron.job.delete" -> deleteJob(params, connectionUserId);
            case "cron.job.toggle" -> toggleJob(params, connectionUserId);
            case "cron.job.preview" -> previewJob(params, connectionUserId);
            case "cron.job.run_now" -> runNowJob(params, connectionUserId);
            case "cron.job.stop_runs" -> stopRunsJob(params);
            case "cron.job.permission_resumed" -> permissionResumed(params);
            default -> throw new CronApiException("METHOD_NOT_FOUND", "unknown method: " + method,
                    org.springframework.http.HttpStatus.NOT_FOUND);
        };
    }

    private Object listJobs(Map<String, Object> params, String connectionUserId) {
        CronTenantIdentity identity = identity(params, connectionUserId);
        String projectId = params.containsKey("project_id")
                ? String.valueOf(params.getOrDefault("project_id", "")) : null;
        return Map.of("jobs", service.list(identity, projectId, personalAppIds(params)));
    }

    private Object getJob(Map<String, Object> params, String connectionUserId) {
        String jobId = requireId(params);
        return Map.of("job", service.get(identity(params, connectionUserId), jobId));
    }

    private Object createJob(Map<String, Object> params, String connectionSessionId, String connectionUserId) {
        Map<String, Object> create = new LinkedHashMap<>(params);
        if (connectionSessionId != null && !connectionSessionId.isBlank()) {
            create.put("session_id", connectionSessionId);
        }
        if (create.containsKey("wake_offset_seconds")) {
            create.put("wake_offset_seconds", lenientInt(create.get("wake_offset_seconds")));
        }
        if (create.containsKey("timeout_seconds")) {
            requireInt(create.get("timeout_seconds"), "timeout_seconds");
        }
        if (create.containsKey("mcp")) {
            create.put("mcp", normalizeMcpValue(create.get("mcp")));
        }
        CronTenantIdentity identity = identity(create, connectionUserId);
        CronJobCreateRequest request = MAPPER.convertValue(create, CronJobCreateRequest.class);
        return Map.of("job", service.create(identity, request));
    }

    private Object updateJob(Map<String, Object> params, String connectionUserId) {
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
        return Map.of("job", service.update(identity(params, connectionUserId), jobId, patch));
    }

    private Object deleteJob(Map<String, Object> params, String connectionUserId) {
        String jobId = requireId(params);
        Object deleteSessions = params.get("delete_sessions");
        boolean isCascade = !(deleteSessions instanceof Boolean isFlag) || isFlag;
        service.delete(identity(params, connectionUserId), jobId, isCascade);
        return Map.of("deleted", true);
    }

    private Object toggleJob(Map<String, Object> params, String connectionUserId) {
        String jobId = requireId(params);
        CronTenantIdentity identity = identity(params, connectionUserId);
        Object enabled = params.get("enabled");
        if (!(enabled instanceof Boolean isFlag)) {
            throw CronApiException.badRequest("enabled must be boolean");
        }
        return Map.of("job", service.toggle(identity, jobId, isFlag));
    }

    private Object previewJob(Map<String, Object> params, String connectionUserId) {
        String jobId = requireId(params);
        CronTenantIdentity identity = identity(params, connectionUserId);
        int count = previewCount(params);
        return Map.of("next", service.preview(identity, jobId, count));
    }

    private static int previewCount(Map<String, Object> params) {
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
        } else {
            count = 5;
        }
        return count;
    }

    private Object runNowJob(Map<String, Object> params, String connectionUserId) {
        String jobId = requireId(params);
        return service.runNow(identity(params, connectionUserId), jobId);
    }

    private Object stopRunsJob(Map<String, Object> params) {
        // Internal: stop the active runs of one job (used when a project is hidden).
        service.stopRuns(requireId(params));
        return Map.of("stopped", true);
    }

    private Object permissionResumed(Map<String, Object> params) {
        // Internal counterpart of Python mark_permission_resume_succeeded: the gateway
        // reports that the user's approval turn on the execution session has finished.
        service.markPermissionResumed(str(params.get("session_id")));
        return Map.of("ok", true);
    }

    private static String requireId(Map<String, Object> params) {
        Object raw = params.get("id");
        String id;
        if (raw == null) {
            id = "";
        } else if (raw instanceof Boolean isFlag) {
            id = isFlag ? "true" : "";
        } else if (raw instanceof Number number && number.doubleValue() == 0D) {
            id = "";
        } else {
            id = String.valueOf(raw).trim();
        }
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
        return isEnterprise ? CronTenantIdentity.require(group, bot, user)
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

    /**
     * Python safe_int for create params: non-numeric offsets are treated as zero.
     *
     * @param raw raw offset value
     * @return parsed integer or zero
     */
    private static int lenientInt(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException invalid) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * Python int() validation for create payload fields: non-integers fail with BAD_REQUEST.
     *
     * @param raw raw field value
     * @param field field name used in the error message
     */
    private static void requireInt(Object raw, String field) {
        if (raw == null) {
            return;
        }
        if (raw instanceof Number number) {
            if (raw instanceof Boolean) {
                throw CronApiException.badRequest(field + " must be int");
            }
            double value = number.doubleValue();
            if (Double.isFinite(value) && value == Math.rint(value)
                    && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                return;
            }
            throw CronApiException.badRequest(field + " must be int");
        }
        if (raw instanceof String text) {
            try {
                Integer.parseInt(text.trim());
                return;
            } catch (NumberFormatException invalid) {
                throw CronApiException.badRequest(field + " must be int");
            }
        }
        throw CronApiException.badRequest(field + " must be int");
    }

    /**
     * Python normalize_cron_job_mcp: keep trimmed unique strings, anything else becomes null.
     *
     * @param raw raw MCP value
     * @return normalized name list, or null
     */
    private static Object normalizeMcpValue(Object raw) {
        Object result = null;
        if (raw instanceof java.util.List<?> list) {
            java.util.List<String> names = normalizedMcpNames(list);
            if (!names.isEmpty()) {
                result = names;
            }
        }
        return result;
    }

    private static java.util.List<String> normalizedMcpNames(java.util.List<?> list) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Object item : list) {
            addMcpName(names, item);
        }
        return names;
    }

    private static void addMcpName(java.util.List<String> names, Object item) {
        if (item instanceof String text) {
            String name = text.trim();
            if (!name.isEmpty() && !names.contains(name)) {
                names.add(name);
            }
        }
    }
}
