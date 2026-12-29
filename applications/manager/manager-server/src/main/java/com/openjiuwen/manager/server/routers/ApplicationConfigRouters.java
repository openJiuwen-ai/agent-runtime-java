/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.applicationconfig.AuditLogConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.ContentMaskingConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.CronPolicyService;
import com.openjiuwen.manager.server.core.applicationconfig.HubPackageCatalog;
import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRuleService;
import com.openjiuwen.manager.server.core.applicationconfig.LoggingConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.MemoryConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.ModelResponseLanguageDefaultService;
import com.openjiuwen.manager.server.core.applicationconfig.TaskMemoryConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.TaskMemoryUpsertParams;
import com.openjiuwen.manager.server.core.applicationconfig.UserPreferenceDefaultService;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleCreateBody;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleListQuery;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleUpdateBody;
import com.openjiuwen.manager.server.schemas.ResponseModel;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Application configuration API: log masking rules, logging, content masking, cron policy,
 * user preference / model response language defaults, task memory, memory and audit log
 * configuration per cluster, plus the Hub package catalog.
 *
 * <p>Python mounts {@code application_config_router} under {@code /api/v1/instances} and
 * {@code package_catalog_router} under {@code /api/v1}, both inside the admin subtree
 * ({@code get_current_user} + {@code require_admin}, see manager_server/routers/register.py).
 * Both routers are served by this controller. The admin guard runs in a {@link ModelAttribute}
 * method, which Spring MVC invokes before the handler arguments (request bodies) are bound and
 * validated, so a request is rejected with 401/403 before any 422, as in FastAPI.
 *
 * <p>Service {@code ValueError}s ({@link IllegalArgumentException}) map to HTTP 400, or 404 when
 * the message contains {@code "not found"} for deletes; the error body comes from the app-wide
 * exception advice that renders {@code HTTPException(status, detail)}.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class ApplicationConfigRouters {
    /** Same as Python {@code INSTANCES_PREFIX} in manager_server/routers/register.py. */
    private static final String INSTANCES = "/instances";

    private static final String NOT_FOUND = "not found";

    private final AuthGuards authGuards;

    private final LogMaskingRuleService logMaskingRuleService;

    private final LoggingConfigService loggingConfigService;

    private final ContentMaskingConfigService contentMaskingConfigService;

    private final CronPolicyService cronPolicyService;

    private final UserPreferenceDefaultService userPreferenceDefaultService;

    private final ModelResponseLanguageDefaultService modelResponseLanguageDefaultService;

    private final TaskMemoryConfigService taskMemoryConfigService;

    private final MemoryConfigService memoryConfigService;

    private final AuditLogConfigService auditLogConfigService;

    private final HubPackageCatalog hubPackageCatalog;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param logMaskingRuleService log masking rule service
     * @param loggingConfigService logging config service
     * @param contentMaskingConfigService content masking config service
     * @param cronPolicyService cron policy service
     * @param userPreferenceDefaultService user preference default service
     * @param modelResponseLanguageDefaultService model response language default service
     * @param taskMemoryConfigService task memory config service
     * @param memoryConfigService memory config service
     * @param auditLogConfigService audit log config service
     * @param hubPackageCatalog Hub platform package catalog client
     */
    public ApplicationConfigRouters(
            AuthGuards authGuards,
            LogMaskingRuleService logMaskingRuleService,
            LoggingConfigService loggingConfigService,
            ContentMaskingConfigService contentMaskingConfigService,
            CronPolicyService cronPolicyService,
            UserPreferenceDefaultService userPreferenceDefaultService,
            ModelResponseLanguageDefaultService modelResponseLanguageDefaultService,
            TaskMemoryConfigService taskMemoryConfigService,
            MemoryConfigService memoryConfigService,
            AuditLogConfigService auditLogConfigService,
            HubPackageCatalog hubPackageCatalog) {
        this.authGuards = authGuards;
        this.logMaskingRuleService = logMaskingRuleService;
        this.loggingConfigService = loggingConfigService;
        this.contentMaskingConfigService = contentMaskingConfigService;
        this.cronPolicyService = cronPolicyService;
        this.userPreferenceDefaultService = userPreferenceDefaultService;
        this.modelResponseLanguageDefaultService = modelResponseLanguageDefaultService;
        this.taskMemoryConfigService = taskMemoryConfigService;
        this.memoryConfigService = memoryConfigService;
        this.auditLogConfigService = auditLogConfigService;
        this.hubPackageCatalog = hubPackageCatalog;
    }

    /**
     * Admin subtree guard of register.py: {@code get_current_user} then {@code require_admin}
     * (which depends on {@code require_manager_surface}).
     *
     * @param authorization the {@code Authorization} header, may be absent
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization) {
        var user = authGuards.getCurrentUser(authorization);
        authGuards.requireAdmin(authGuards.requireManagerSurface(user));
    }

    // ------------------------------------------------------------------ log masking rules

    /**
     * {@code GET /api/v1/instances/{cluster_id}/log-masking-rules}.
     *
     * @param clusterId cluster id
     * @param enabled filter on enabled flag
     * @param source filter on source: builtin, custom
     * @param search search in rule id, name, description, pattern, replacement, priority, source
     * @param sortBy sort field: rule_name, description, pattern, replacement, priority, updated_at
     * @param sortOrder sort direction: asc, desc
     * @return the paged list
     */
    @GetMapping(INSTANCES + "/{cluster_id}/log-masking-rules")
    public ResponseModel<Object> listLogMaskingRules(
            @PathVariable("cluster_id") String clusterId,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "source", required = false) String source,
            @RequestParam(value = "search", required = false) String search,
            @RequestParam(value = "sort_by", required = false) String sortBy,
            @RequestParam(value = "sort_order", required = false) String sortOrder) {
        LogMaskingRuleListQuery query = new LogMaskingRuleListQuery(enabled, source, search, sortBy, sortOrder);
        Object data;
        try {
            data = logMaskingRuleService.list(clusterId, query);
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/log-masking-rules/{rule_id}}.
     *
     * @param clusterId cluster id
     * @param ruleId rule id
     * @return the rule
     */
    @GetMapping(INSTANCES + "/{cluster_id}/log-masking-rules/{rule_id}")
    public ResponseModel<Object> getLogMaskingRule(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("rule_id") String ruleId) {
        Object row;
        try {
            row = unwrap(logMaskingRuleService.get(clusterId, ruleId));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        if (row == null) {
            throw httpError(HttpStatus.NOT_FOUND, "log masking rule not found");
        }
        return ok(row);
    }

    /**
     * {@code POST /api/v1/instances/{cluster_id}/log-masking-rules}.
     *
     * @param clusterId cluster id
     * @param body the new rule
     * @return the created rule
     */
    @PostMapping(INSTANCES + "/{cluster_id}/log-masking-rules")
    public ResponseModel<Object> createLogMaskingRule(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody LogMaskingRuleCreateBody body) {
        Object row;
        try {
            row = logMaskingRuleService.create(clusterId, body);
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(row);
    }

    /**
     * {@code PATCH /api/v1/instances/{cluster_id}/log-masking-rules/{rule_id}}.
     *
     * @param clusterId cluster id
     * @param ruleId rule id
     * @param body the fields to change
     * @return the updated rule
     */
    @PatchMapping(INSTANCES + "/{cluster_id}/log-masking-rules/{rule_id}")
    public ResponseModel<Object> patchLogMaskingRule(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("rule_id") String ruleId,
            @Valid @RequestBody LogMaskingRuleUpdateBody body) {
        Object row;
        try {
            row = unwrap(logMaskingRuleService.update(clusterId, ruleId, body));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        if (row == null) {
            throw httpError(HttpStatus.NOT_FOUND, "log masking rule not found");
        }
        return ok(row);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/log-masking-rules/{rule_id}}.
     *
     * @param clusterId cluster id
     * @param ruleId rule id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/log-masking-rules/{rule_id}")
    public ResponseModel<Object> deleteLogMaskingRule(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("rule_id") String ruleId) {
        try {
            logMaskingRuleService.delete(clusterId, ruleId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ logging

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/logging}.
     *
     * @param clusterId cluster id
     * @param body logging levels
     * @return the stored config
     */
    @PutMapping(INSTANCES + "/{cluster_id}/logging")
    public ResponseModel<Object> upsertLoggingConfig(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody LoggingConfigUpsertRequest body) {
        Object data;
        try {
            data = loggingConfigService.upsert(
                    clusterId,
                    body.level(),
                    body.consoleLevel(),
                    body.gateway(),
                    body.channel(),
                    body.agentServer(),
                    body.full(),
                    body.harness());
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/logging}.
     *
     * @param clusterId cluster id
     * @return the stored config
     */
    @GetMapping(INSTANCES + "/{cluster_id}/logging")
    public ResponseModel<Object> getLoggingConfig(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(loggingConfigService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "logging config not found");
        }
        return ok(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/logging}.
     *
     * @param clusterId cluster id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/logging")
    public ResponseModel<Object> deleteLoggingConfig(@PathVariable("cluster_id") String clusterId) {
        try {
            loggingConfigService.delete(clusterId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ content masking

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/content-masking}.
     *
     * @param clusterId cluster id
     * @param body the whole content masking config
     * @return the stored config
     */
    @PutMapping(INSTANCES + "/{cluster_id}/content-masking")
    public ResponseModel<Object> upsertContentMasking(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody ContentMaskingUpsertRequest body) {
        List<Map<String, Object>> rules = new ArrayList<>(body.rules().size());
        for (ContentMaskingRuleRequest rule : body.rules()) {
            // Equivalent of rule.model_dump().
            Map<String, Object> dumped = new LinkedHashMap<>();
            dumped.put("title", rule.title());
            dumped.put("pattern", rule.pattern());
            rules.add(dumped);
        }
        Object data;
        try {
            data = contentMaskingConfigService.upsert(clusterId, body.enabled(), rules);
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/content-masking}.
     *
     * @param clusterId cluster id
     * @return the stored config
     */
    @GetMapping(INSTANCES + "/{cluster_id}/content-masking")
    public ResponseModel<Object> getContentMasking(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(contentMaskingConfigService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "content masking config not found");
        }
        return ok(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/content-masking}.
     *
     * @param clusterId cluster id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/content-masking")
    public ResponseModel<Object> deleteContentMasking(@PathVariable("cluster_id") String clusterId) {
        try {
            contentMaskingConfigService.delete(clusterId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ package catalog

    /**
     * {@code GET /api/v1/package-catalog}: experts and expert teams on the Hub platform. Not
     * bound to a cluster.
     *
     * @return the catalog
     */
    @GetMapping("/package-catalog")
    public ResponseModel<Object> getPackageCatalog() {
        Object data = hubPackageCatalog.fetchPlatformPackageCatalog();
        return ok(data);
    }

    // ------------------------------------------------------------------ cron policy

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/cron-policy}.
     *
     * @param clusterId cluster id
     * @param body the policy
     * @return the stored policy
     */
    @PutMapping(INSTANCES + "/{cluster_id}/cron-policy")
    public ResponseModel<Object> upsertCronPolicy(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody CronPolicyUpsertRequest body) {
        // Range already validated to [0, INT32_MAX], so the narrowing cannot overflow.
        int maxJobsPerUser = Math.toIntExact(body.maxJobsPerUser());
        Object data;
        try {
            data = cronPolicyService.upsert(clusterId, maxJobsPerUser);
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/cron-policy}.
     *
     * @param clusterId cluster id
     * @return the stored policy
     */
    @GetMapping(INSTANCES + "/{cluster_id}/cron-policy")
    public ResponseModel<Object> getCronPolicy(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(cronPolicyService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "cron policy not found");
        }
        return ok(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/cron-policy}.
     *
     * @param clusterId cluster id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/cron-policy")
    public ResponseModel<Object> deleteCronPolicy(@PathVariable("cluster_id") String clusterId) {
        try {
            cronPolicyService.delete(clusterId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ user preference default

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/user-preference-default}: writes the cluster
     * default language. Pushes Gateway {@code __default__} first and writes the MDB mirror only
     * after that succeeded. There is no DELETE.
     *
     * @param clusterId cluster id
     * @param body the default language and optional extras
     * @return the stored default
     */
    @PutMapping(INSTANCES + "/{cluster_id}/user-preference-default")
    public ResponseModel<Object> upsertUserPreferenceDefault(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody UserPreferenceDefaultUpsertRequest body) {
        Object data;
        try {
            // Python passes extras only when it was set in the request (exclude_unset).
            if (body.isExtrasSet()) {
                data = userPreferenceDefaultService.upsert(
                        clusterId, body.getPreferredLanguage(), body.getExtras());
            } else {
                data = userPreferenceDefaultService.upsert(clusterId, body.getPreferredLanguage());
            }
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/user-preference-default}.
     *
     * @param clusterId cluster id
     * @return the stored default
     */
    @GetMapping(INSTANCES + "/{cluster_id}/user-preference-default")
    public ResponseModel<Object> getUserPreferenceDefault(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(userPreferenceDefaultService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "user preference default not found");
        }
        return ok(data);
    }

    // ------------------------------------------------------------------ model response language

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/model-response-language-default}: writes the
     * cluster default model response language. Pushes to the Gateway first and writes the mirror
     * only after that succeeded. There is no DELETE.
     *
     * @param clusterId cluster id
     * @param body the default language
     * @return the stored default
     */
    @PutMapping(INSTANCES + "/{cluster_id}/model-response-language-default")
    public ResponseModel<Object> upsertModelResponseLanguageDefault(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody ModelResponseLanguageDefaultUpsertRequest body) {
        Object data;
        try {
            data = modelResponseLanguageDefaultService.upsert(clusterId, body.modelResponseLanguage());
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/model-response-language-default}.
     *
     * @param clusterId cluster id
     * @return the stored default
     */
    @GetMapping(INSTANCES + "/{cluster_id}/model-response-language-default")
    public ResponseModel<Object> getModelResponseLanguageDefault(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(modelResponseLanguageDefaultService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "model response language default not found");
        }
        return ok(data);
    }

    // ------------------------------------------------------------------ task memory

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/task-memory}.
     *
     * @param clusterId cluster id
     * @param body the task memory config
     * @return the stored config
     */
    @PutMapping(INSTANCES + "/{cluster_id}/task-memory")
    public ResponseModel<Object> upsertTaskMemory(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody TaskMemoryUpsertRequest body) {
        TaskMemoryUpsertParams params = new TaskMemoryUpsertParams(
                body.enabled(),
                body.llmModel(),
                body.embeddingModel(),
                body.apiKey(),
                body.apiBase(),
                body.retrievalAlgo(),
                body.summaryAlgo());
        Object data;
        try {
            data = taskMemoryConfigService.upsert(clusterId, params);
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/task-memory}. The service raises a "not found"
     * error itself, mapped to 404.
     *
     * @param clusterId cluster id
     * @return the stored config
     */
    @GetMapping(INSTANCES + "/{cluster_id}/task-memory")
    public ResponseModel<Object> getTaskMemory(@PathVariable("cluster_id") String clusterId) {
        Object data;
        try {
            data = unwrap(taskMemoryConfigService.get(clusterId));
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/task-memory}.
     *
     * @param clusterId cluster id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/task-memory")
    public ResponseModel<Object> deleteTaskMemory(@PathVariable("cluster_id") String clusterId) {
        try {
            taskMemoryConfigService.delete(clusterId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ memory

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/memory}.
     *
     * @param clusterId cluster id
     * @param body wrapper holding the memory section
     * @return the stored config
     */
    @PutMapping(INSTANCES + "/{cluster_id}/memory")
    public ResponseModel<Object> upsertMemoryConfig(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody MemoryConfigUpsertRequest body) {
        Object data;
        try {
            data = memoryConfigService.upsert(clusterId, body.body());
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/memory}.
     *
     * @param clusterId cluster id
     * @return the stored config
     */
    @GetMapping(INSTANCES + "/{cluster_id}/memory")
    public ResponseModel<Object> getMemoryConfig(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(memoryConfigService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "memory config not found");
        }
        return ok(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/memory}.
     *
     * @param clusterId cluster id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/memory")
    public ResponseModel<Object> deleteMemoryConfig(@PathVariable("cluster_id") String clusterId) {
        try {
            memoryConfigService.delete(clusterId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ audit log

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/audit-log}. Only the keys present in the request
     * are passed to the service ({@code model_dump(exclude_unset=True)}).
     *
     * @param clusterId cluster id
     * @param body the section 5.2 payload
     * @return the stored config
     */
    @PutMapping(INSTANCES + "/{cluster_id}/audit-log")
    public ResponseModel<Object> upsertAuditLogConfig(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody AuditLogUpsertRequest body) {
        Map<String, Object> payload = body.toPayload();
        Object data;
        try {
            data = auditLogConfigService.upsert(clusterId, payload);
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/audit-log}.
     *
     * @param clusterId cluster id
     * @return the stored config
     */
    @GetMapping(INSTANCES + "/{cluster_id}/audit-log")
    public ResponseModel<Object> getAuditLogConfig(@PathVariable("cluster_id") String clusterId) {
        Object data = unwrap(auditLogConfigService.get(clusterId));
        if (data == null) {
            throw httpError(HttpStatus.NOT_FOUND, "audit log config not found");
        }
        return ok(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/audit-log}.
     *
     * @param clusterId cluster id
     * @return success without data
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/audit-log")
    public ResponseModel<Object> deleteAuditLogConfig(@PathVariable("cluster_id") String clusterId) {
        try {
            auditLogConfigService.delete(clusterId);
        } catch (IllegalArgumentException exc) {
            throw notFoundOrBadRequest(exc);
        }
        return ok(null);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Builds {@code ResponseModel(code=200, message="success", data=data)}.
     */
    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    /**
     * Accepts both service styles for "maybe absent" results: an {@link Optional} or a nullable
     * value. Returns the value, or {@code null} when absent (Python {@code None}).
     */
    private static Object unwrap(Object result) {
        if (result instanceof Optional<?> optional) {
            return optional.orElse(null);
        }
        return result;
    }

    /** Python {@code HTTPException(status_code=400, detail=str(exc))}. */
    private static ResponseStatusException badRequest(IllegalArgumentException exc) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
    }

    /** Maps a service error to 404 when its message contains "not found", otherwise to 400. */
    private static ResponseStatusException notFoundOrBadRequest(IllegalArgumentException exc) {
        String detail = String.valueOf(exc.getMessage());
        if (detail.contains(NOT_FOUND)) {
            return new ResponseStatusException(HttpStatus.NOT_FOUND, detail, exc);
        }
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail, exc);
    }

    /** Python {@code HTTPException(status_code=status, detail=detail)}. */
    private static ResponseStatusException httpError(HttpStatus status, String detail) {
        return new ResponseStatusException(status, detail);
    }
}
