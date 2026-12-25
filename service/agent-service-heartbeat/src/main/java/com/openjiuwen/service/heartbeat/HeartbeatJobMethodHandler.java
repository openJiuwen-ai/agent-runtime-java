/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Gateway-facing {@code heartbeat.job.*} method dispatcher translating the
 * Python web/TUI handler envelope {@code {ok, payload/error, code}}.
 *
 * @since 0.1.6
 */
public class HeartbeatJobMethodHandler {
    private final HeartbeatJobService service;

    /**
     * Creates the handler.
     *
     * @param service heartbeat job service
     */
    public HeartbeatJobMethodHandler(HeartbeatJobService service) {
        this.service = service;
    }

    /**
     * Dispatches one heartbeat.job.* request.
     *
     * @param method RPC method name
     * @param params request params
     * @param accessSessionId authenticated session id
     * @param allowAllVisible whether heartbeat.jobs.all permission is granted
     * @return response envelope
     */
    public Map<String, Object> handle(String method, Map<String, Object> params, String accessSessionId,
            boolean allowAllVisible) {
        Map<String, Object> safe = params == null ? Map.of() : params;
        try {
            Object payload = dispatch(method, safe, accessSessionId, allowAllVisible);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("payload", payload);
            return response;
        } catch (HeartbeatException exception) {
            return error(exception.getCode(), exception.getMessage());
        } catch (IllegalArgumentException exception) {
            return error("BAD_REQUEST", exception.getMessage());
        } catch (IllegalStateException exception) {
            return error("INTERNAL_ERROR", exception.getMessage());
        }
    }

    private Object dispatch(String method, Map<String, Object> params, String accessSessionId,
            boolean allowAllVisible) {
        if (method == null) {
            throw HeartbeatException.badRequest("method is required");
        }
        return switch (method) {
            case "heartbeat.job.list" -> {
                Map<String, Object> result = service.listJobs(params, accessSessionId, allowAllVisible);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("jobs", result.get("jobs"));
                yield payload;
            }
            case "heartbeat.job.meta" -> service.getMeta();
            case "heartbeat.job.get" -> {
                String jobId = requireId(params);
                Map<String, Object> job = service.getJob(jobId, accessSessionId);
                if (job == null) {
                    throw HeartbeatException.notFound("job not found");
                }
                yield Map.of("job", job);
            }
            case "heartbeat.job.create" -> {
                Map<String, Object> create = new LinkedHashMap<>(params);
                create.put("channel_id", "web");
                if (accessSessionId != null && !accessSessionId.isBlank()) {
                    create.put("session_id", accessSessionId);
                }
                create.put("source", "web_rpc");
                yield Map.of("job", service.createJob(create, null));
            }
            case "heartbeat.job.update" -> {
                String jobId = requireId(params);
                Object rawPatch = params.get("patch");
                if (!(rawPatch instanceof Map<?, ?> patchMap)) {
                    throw HeartbeatException.badRequest("patch must be object");
                }
                Map<String, Object> patch = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : patchMap.entrySet()) {
                    if (entry.getKey() != null) {
                        patch.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                yield Map.of("job", service.updateJob(jobId, patch, accessSessionId));
            }
            case "heartbeat.job.delete" -> {
                String jobId = requireId(params);
                yield service.deleteJob(jobId, accessSessionId);
            }
            case "heartbeat.job.toggle" -> {
                String jobId = requireId(params);
                Object enabled = params.get("enabled");
                if (!(enabled instanceof Boolean flag)) {
                    throw HeartbeatException.badRequest("enabled must be boolean");
                }
                yield Map.of("job", service.toggleJob(jobId, flag, accessSessionId));
            }
            case "heartbeat.job.preview" -> {
                String jobId = requireId(params);
                int count = 5;
                Object rawCount = params.get("count");
                if (rawCount instanceof Number number && number.intValue() > 0) {
                    count = number.intValue();
                }
                yield service.previewJob(jobId, count, accessSessionId);
            }
            case "heartbeat.job.run_now" -> {
                String jobId = requireId(params);
                Object rawReschedule = params.get("reschedule");
                boolean reschedule = false;
                if (rawReschedule != null) {
                    if (!(rawReschedule instanceof Boolean flag)) {
                        throw HeartbeatException.badRequest("reschedule must be boolean");
                    }
                    reschedule = flag;
                }
                yield service.runNow(jobId, reschedule, accessSessionId);
            }
            case "heartbeat.job.cancel" -> {
                String jobId = requireId(params);
                Object rawPause = params.get("pause_schedule");
                boolean pauseSchedule = false;
                if (rawPause != null) {
                    if (!(rawPause instanceof Boolean flag)) {
                        throw HeartbeatException.badRequest("pause_schedule must be boolean");
                    }
                    pauseSchedule = flag;
                }
                yield service.cancelRun(jobId, pauseSchedule, accessSessionId);
            }
            default -> throw HeartbeatException.badRequest("unknown heartbeat method: " + method);
        };
    }

    private static String requireId(Map<String, Object> params) {
        Object raw = params.get("id");
        String id = raw == null ? "" : String.valueOf(raw).trim();
        if (id.isEmpty()) {
            throw HeartbeatException.badRequest("id is required");
        }
        return id;
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", false);
        response.put("error", message == null ? "heartbeat operation failed" : message);
        response.put("code", code == null ? "INTERNAL_ERROR" : code);
        return response;
    }
}
