/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * HTTP surface matching the Python enterprise Gateway cron API:
 * {@code /api/v1/cron/jobs*}, {@code /api/v1/cron/runs/live} and
 * {@code /api/v1/cron-policy}.
 *
 * @since 0.1.5
 */
@RestController
@RequestMapping("/api/v1")
public class CronJobController {
    private static final Logger LOG = LoggerFactory.getLogger(CronJobController.class);
    private static final String HEADER_GROUP = "X-Group-Id";
    private static final String HEADER_BOT = "X-Bot-Id";
    private static final String HEADER_USER = "X-User-Id";
    private static final String HEADER_REQUEST_ID = "X-Request-Id";
    private static final String GROUP = "group_id";
    private static final String BOT = "bot_id";
    private static final String USER = "user_id";
    private static final long DEFAULT_SSE_TIMEOUT_MS = 0L;

    private final CronJobService service;
    private final CronPolicyService policyService;
    private final CronLiveHub liveHub;
    private final GatewayCronProperties properties;

    /**
     * Creates the controller.
     *
     * @param service cron job service
     * @param policyService cron policy service
     * @param liveHub live SSE hub
     * @param properties cron module properties
     */
    public CronJobController(CronJobService service, CronPolicyService policyService, CronLiveHub liveHub,
            GatewayCronProperties properties) {
        this.service = service;
        this.policyService = policyService;
        this.liveHub = liveHub;
        this.properties = properties;
    }

    /**
     * Lists cron jobs for the current tenant identity.
     *
     * @param projectId optional project filter
     * @param request HTTP request carrying identity headers
     * @return Python-compatible envelope with {@code jobs}
     */
    @GetMapping(value = "/cron/jobs", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> list(
            @RequestParam(name = "project_id", required = false) String projectId, HttpServletRequest request) {
        return envelope("cron.job.list", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, null);
            List<CronJobView> jobs = service.list(identity, projectId);
            return Map.of("jobs", jobs);
        });
    }

    /**
     * Returns cron metadata (modes/timeouts/defaults).
     *
     * @param request HTTP request
     * @return envelope with metadata
     */
    @GetMapping(value = "/cron/jobs/meta", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> meta(HttpServletRequest request) {
        return envelope("cron.job.meta", request, service::meta);
    }

    /**
     * Creates a cron job.
     *
     * @param body create request
     * @param request HTTP request
     * @return envelope with {@code job}
     */
    @PostMapping(value = "/cron/jobs", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> create(@RequestBody CronJobCreateRequest body,
            HttpServletRequest request) {
        return envelope("cron.job.create", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request,
                    Map.of(GROUP, nullToEmpty(body.groupId()), BOT, nullToEmpty(body.botId()),
                            USER, nullToEmpty(body.userId())));
            return Map.of("job", service.create(identity, body));
        });
    }

    /**
     * Gets one cron job.
     *
     * @param id job id
     * @param request HTTP request
     * @return envelope with {@code job}
     */
    @GetMapping(value = "/cron/jobs/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> get(@PathVariable("id") String id, HttpServletRequest request) {
        return envelope("cron.job.get", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, null);
            return Map.of("job", service.get(identity, id));
        });
    }

    /**
     * Updates a cron job with a patch object.
     *
     * @param id job id
     * @param body request body containing {@code patch}
     * @param request HTTP request
     * @return envelope with updated {@code job}
     */
    @PatchMapping(value = "/cron/jobs/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> update(@PathVariable("id") String id,
            @RequestBody Map<String, Object> body, HttpServletRequest request) {
        return envelope("cron.job.update", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, identityFields(body));
            Object patchRaw = body == null ? null : body.get("patch");
            Map<String, Object> patch = asMap(patchRaw);
            if (patch.isEmpty() && body != null) {
                Map<String, Object> flat = new LinkedHashMap<>(body);
                flat.remove("patch");
                flat.remove(GROUP);
                flat.remove(BOT);
                flat.remove(USER);
                patch = flat;
            }
            return Map.of("job", service.update(identity, id, patch));
        });
    }

    /**
     * Deletes a cron job.
     *
     * @param id job id
     * @param body optional body
     * @param request HTTP request
     * @return envelope with {@code deleted=true}
     */
    @DeleteMapping(value = "/cron/jobs/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> delete(@PathVariable("id") String id,
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return envelope("cron.job.delete", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, identityFields(body));
            service.delete(identity, id);
            return Map.of("deleted", true);
        });
    }

    /**
     * Toggles enabled state using a strict boolean.
     *
     * @param id job id
     * @param body body containing {@code enabled}
     * @param request HTTP request
     * @return envelope with updated {@code job}
     */
    @PostMapping(value = "/cron/jobs/{id}/actions/toggle", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> toggle(@PathVariable("id") String id,
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return envelope("cron.job.toggle", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, identityFields(body));
            Object enabled = body == null ? null : body.get("enabled");
            if (!(enabled instanceof Boolean isBool)) {
                throw CronApiException.badRequest("enabled must be boolean");
            }
            return Map.of("job", service.toggle(identity, id, isBool));
        });
    }

    /**
     * Previews upcoming wake/push times.
     *
     * @param id job id
     * @param count optional count, clamped 1..50
     * @param body optional body with count
     * @param request HTTP request
     * @return envelope with {@code next}
     */
    @PostMapping(value = "/cron/jobs/{id}/actions/preview", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> preview(@PathVariable("id") String id,
            @RequestParam(name = "count", required = false) Integer count,
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return envelope("cron.job.preview", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, identityFields(body));
            Integer effective = count;
            if (effective == null && body != null && body.get("count") != null) {
                effective = toInteger(body.get("count"));
            }
            return Map.of("next", service.preview(identity, id, effective));
        });
    }

    /**
     * Runs a cron job immediately.
     *
     * @param id job id
     * @param body optional body
     * @param request HTTP request
     * @return envelope with run_now payload
     */
    @PostMapping(value = "/cron/jobs/{id}/actions/run-now", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> runNow(@PathVariable("id") String id,
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return envelope("cron.job.run_now", request, () -> {
            CronTenantIdentity identity = identityFromHeaders(request, identityFields(body));
            return service.runNow(identity, id);
        });
    }

    /**
     * Internal bridge endpoint: clears a permission hold after the Gateway
     * finishes an approval resume (Python {@code mark_permission_resume_succeeded}).
     *
     * @param body body containing {@code session_id}
     * @return plain ok response
     */
    @PostMapping(value = "/cron/internal/permission-resumed", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> permissionResumed(@RequestBody(required = false) Map<String, Object> body) {
        String sessionId = body == null ? "" : asString(body.get("session_id"));
        service.markPermissionResumed(sessionId == null ? "" : sessionId.trim());
        return Map.of("ok", true);
    }

    /**
     * Subscribes to live cron run notifications for the current identity.
     *
     * @param request HTTP request carrying identity headers
     * @return SSE emitter
     */
    @GetMapping(value = "/cron/runs/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter live(HttpServletRequest request) {
        CronTenantIdentity identity = identityFromHeaders(request, null);
        // Ownership/identity validation mirrors Python: list can fail with BAD_REQUEST.
        service.list(identity, null);
        String scope = identity.groupId() + "|" + identity.botId() + "|" + identity.userId();
        long timeout = properties.getLiveTimeoutMs() > 0 ? properties.getLiveTimeoutMs() : DEFAULT_SSE_TIMEOUT_MS;
        return liveHub.subscribe(scope, timeout);
    }

    /**
     * Upserts the cron policy.
     *
     * @param body body containing {@code max_jobs_per_user}
     * @param request HTTP request
     * @return envelope with stored policy
     */
    @PutMapping(value = "/cron-policy", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> putPolicy(@RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        return envelope("cron-policy.put", request, () -> {
            Object raw = body == null ? null : body.get("max_jobs_per_user");
            return policyService.upsert(raw);
        });
    }

    /**
     * Deletes the cron policy.
     *
     * @param request HTTP request
     * @return envelope with {@code deleted=true}
     */
    @DeleteMapping(value = "/cron-policy", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deletePolicy(HttpServletRequest request) {
        return envelope("cron-policy.delete", request, () -> {
            policyService.delete();
            return Map.of("deleted", true);
        });
    }

    private ResponseEntity<Map<String, Object>> envelope(String method, HttpServletRequest request,
            Supplier<Object> supplier) {
        String requestId = requestId(request);
        try {
            Object data = supplier.get();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("request_id", requestId);
            body.put("ok", true);
            body.put("data", data);
            body.put("metadata", metadata(method));
            return ResponseEntity.ok().header(HEADER_REQUEST_ID, requestId).body(body);
        } catch (CronApiException exception) {
            return error(requestId, method, exception.getStatus(), exception.getCode(), exception.getMessage());
        } catch (CronPersistenceException exception) {
            LOG.error("cron persistence failure method={}", method, exception);
            return error(requestId, method, org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR", "cron persistence unavailable");
        }
    }

    private static ResponseEntity<Map<String, Object>> error(String requestId, String method,
            org.springframework.http.HttpStatus status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("details", Map.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", requestId);
        body.put("ok", false);
        body.put("error", error);
        body.put("metadata", metadata(method));
        return ResponseEntity.status(status).header(HEADER_REQUEST_ID, requestId).body(body);
    }

    private static Map<String, Object> metadata(String method) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("method", method);
        return metadata;
    }

    private static String requestId(HttpServletRequest request) {
        String header = request == null ? null : request.getHeader(HEADER_REQUEST_ID);
        return header == null || header.isBlank() ? UUID.randomUUID().toString().replace("-", "") : header;
    }

    private static CronTenantIdentity identityFromHeaders(HttpServletRequest request,
            Map<String, String> fallback) {
        String group = firstNonBlank(header(request, HEADER_GROUP), fallbackValue(fallback, GROUP),
                request == null ? null : request.getParameter(GROUP));
        String bot = firstNonBlank(header(request, HEADER_BOT), fallbackValue(fallback, BOT),
                request == null ? null : request.getParameter(BOT));
        String user = firstNonBlank(header(request, HEADER_USER), fallbackValue(fallback, USER),
                request == null ? null : request.getParameter(USER));
        return CronTenantIdentity.require(group, bot, user);
    }

    private static String header(HttpServletRequest request, String name) {
        String result = null;
        if (request != null) {
            result = request.getHeader(name);
        }
        return result;
    }

    private static String fallbackValue(Map<String, String> fallback, String key) {
        String result = null;
        if (fallback != null) {
            result = fallback.get(key);
        }
        return result;
    }

    private static Map<String, String> identityFields(Map<String, Object> body) {
        if (body == null) {
            return Map.of();
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(GROUP, nullToEmpty(asString(body.get(GROUP))));
        fields.put(BOT, nullToEmpty(asString(body.get(BOT))));
        fields.put(USER, nullToEmpty(asString(body.get(USER))));
        return fields;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String asString(Object value) {
        String result = null;
        if (value != null) {
            result = String.valueOf(value);
        }
        return result;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static Map<String, Object> asMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static Integer toInteger(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Integer.valueOf(text.trim());
            } catch (NumberFormatException exception) {
                throw CronApiException.badRequest("count must be an integer");
            }
        }
        throw CronApiException.badRequest("count must be an integer");
    }
}
