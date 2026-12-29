/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.checkTemplateId;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.httpError;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.httpFromValueError;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.ok;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.orNotFound;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.str;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.templateInUseDetail;

import com.openjiuwen.manager.server.core.template.A2uiTemplateService;
import com.openjiuwen.manager.server.core.template.AdvancedConfigTemplateService;
import com.openjiuwen.manager.server.core.template.ExecutionGuardTemplateService;
import com.openjiuwen.manager.server.core.template.ExpertPackageTemplateConflict;
import com.openjiuwen.manager.server.core.template.ExpertPackageTemplateService;
import com.openjiuwen.manager.server.core.template.McpTemplateService;
import com.openjiuwen.manager.server.core.template.PermissionsTemplateService;
import com.openjiuwen.manager.server.core.template.ReactTemplateService;
import com.openjiuwen.manager.server.core.template.RecommendationTemplateService;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainerService;
import com.openjiuwen.manager.server.core.template.ServiceConfigTemplateService;
import com.openjiuwen.manager.server.core.template.SourceConfigTemplateService;
import com.openjiuwen.manager.server.core.template.TemplateInUseError;
import com.openjiuwen.manager.server.schemas.A2uiTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2uiTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2uiTemplateOut;
import com.openjiuwen.manager.server.schemas.A2uiTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateOut;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateOut;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.McpTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.McpTemplateListQuery;
import com.openjiuwen.manager.server.schemas.McpTemplateOut;
import com.openjiuwen.manager.server.schemas.McpTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateListQuery;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateOut;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ReactTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ReactTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ReactTemplateOut;
import com.openjiuwen.manager.server.schemas.ReactTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateListQuery;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateOut;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerUpdateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateImportBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateUpdateBody;

import jakarta.validation.Valid;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of manager_server/routers/template_routers.py.
 *
 * <p>Second half of the global template CRUD API ({@code templates_router}), in Python file order from the
 * middle of the file: expert_package_template, permissions_template, execution_guard_template, a2ui_template,
 * recommendation_template, advanced_config_template, mcp_template, source_config_template, react_template,
 * service_config_template (global; service configuration is synchronised to Runtime, the others can be pushed to
 * Gateway) and service_config_container (container templates bound by runtime templates). The first half lives in
 * {@link TemplateRouters}; shared helpers in {@link TemplateRouterSupport}.
 *
 * <p>Python mounts {@code templates_router} without a prefix in the admin subtree under {@code /api/v1}
 * ({@code get_current_user} + {@code require_admin}, see manager_server/routers/register.py). The admin guard
 * runs in a {@link ModelAttribute} method, which Spring MVC invokes before request bodies are bound and
 * validated, so 401/403 win over 422 as in FastAPI.
 *
 * <p>The per-request service factories of Python ({@code _mcp_template_svc(handler)} and friends) are replaced by
 * injected service beans bound to the shared {@code DbHandler}. {@code ValueError} maps to
 * {@link IllegalArgumentException} and is rendered by {@link TemplateRouterSupport#httpFromValueError}.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class TemplateRoutersPart2 {
    private static final String EXPERT_PACKAGE_TEMPLATE_NOT_FOUND = "expert package template not found";

    private static final String PERMISSIONS_TEMPLATE_NOT_FOUND = "permissions template not found";

    private static final String EXECUTION_GUARD_TEMPLATE_NOT_FOUND = "execution guard template not found";

    private static final String A2UI_TEMPLATE_NOT_FOUND = "a2ui template not found";

    private static final String RECOMMENDATION_TEMPLATE_NOT_FOUND = "recommendation template not found";

    private static final String ADVANCED_CONFIG_TEMPLATE_NOT_FOUND = "advanced config template not found";

    private static final String MCP_TEMPLATE_NOT_FOUND = "mcp template not found";

    private static final String SOURCE_CONFIG_TEMPLATE_NOT_FOUND = "source config template not found";

    private static final String REACT_TEMPLATE_NOT_FOUND = "react template not found";

    private static final String SERVICE_CONFIG_TEMPLATE_NOT_FOUND = "service config template not found";

    private static final String CONTAINER_TEMPLATE_NOT_FOUND = "container template not found";

    private final AuthGuards authGuards;

    private final TemplateRouterSupport support;

    private final ExpertPackageTemplateService expertPackageTemplateSvc;

    private final PermissionsTemplateService permissionsTemplateSvc;

    private final ExecutionGuardTemplateService executionGuardTemplateSvc;

    private final A2uiTemplateService a2uiTemplateSvc;

    private final RecommendationTemplateService recommendationTemplateSvc;

    private final AdvancedConfigTemplateService advancedConfigTemplateSvc;

    private final McpTemplateService mcpTemplateSvc;

    private final SourceConfigTemplateService sourceConfigTemplateSvc;

    private final ReactTemplateService reactTemplateSvc;

    private final ServiceConfigTemplateService serviceConfigTemplateSvc;

    private final ServiceConfigContainerService serviceConfigContainerSvc;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param support shared template router helpers (query binding)
     * @param expertPackageTemplateSvc service bean (Python {@code _expert_package_template_svc})
     * @param permissionsTemplateSvc service bean (Python {@code _permissions_template_svc})
     * @param executionGuardTemplateSvc service bean (Python {@code _execution_guard_template_svc})
     * @param a2uiTemplateSvc service bean (Python {@code _a2ui_template_svc})
     * @param recommendationTemplateSvc service bean (Python {@code _recommendation_template_svc})
     * @param advancedConfigTemplateSvc service bean (Python {@code _advanced_config_template_svc})
     * @param mcpTemplateSvc service bean (Python {@code _mcp_template_svc})
     * @param sourceConfigTemplateSvc service bean (Python {@code _source_config_template_svc})
     * @param reactTemplateSvc service bean (Python {@code _react_template_svc})
     * @param serviceConfigTemplateSvc service bean (Python {@code _service_config_template_svc})
     * @param serviceConfigContainerSvc service bean (Python {@code _service_config_container_svc})
     */
    public TemplateRoutersPart2(AuthGuards authGuards, TemplateRouterSupport support,
            ExpertPackageTemplateService expertPackageTemplateSvc,
            PermissionsTemplateService permissionsTemplateSvc,
            ExecutionGuardTemplateService executionGuardTemplateSvc,
            A2uiTemplateService a2uiTemplateSvc,
            RecommendationTemplateService recommendationTemplateSvc,
            AdvancedConfigTemplateService advancedConfigTemplateSvc,
            McpTemplateService mcpTemplateSvc,
            SourceConfigTemplateService sourceConfigTemplateSvc,
            ReactTemplateService reactTemplateSvc,
            ServiceConfigTemplateService serviceConfigTemplateSvc,
            ServiceConfigContainerService serviceConfigContainerSvc) {
        this.authGuards = authGuards;
        this.support = support;
        this.expertPackageTemplateSvc = expertPackageTemplateSvc;
        this.permissionsTemplateSvc = permissionsTemplateSvc;
        this.executionGuardTemplateSvc = executionGuardTemplateSvc;
        this.a2uiTemplateSvc = a2uiTemplateSvc;
        this.recommendationTemplateSvc = recommendationTemplateSvc;
        this.advancedConfigTemplateSvc = advancedConfigTemplateSvc;
        this.mcpTemplateSvc = mcpTemplateSvc;
        this.sourceConfigTemplateSvc = sourceConfigTemplateSvc;
        this.reactTemplateSvc = reactTemplateSvc;
        this.serviceConfigTemplateSvc = serviceConfigTemplateSvc;
        this.serviceConfigContainerSvc = serviceConfigContainerSvc;
    }

    /**
     * Admin guard of the subtree ({@code Depends(require_admin)} in register.py).
     *
     * @param authorization {@code Authorization} header
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization) {
        var user = authGuards.getCurrentUser(authorization);
        authGuards.requireAdmin(authGuards.requireManagerSurface(user));
    }

    /**
     * Python {@code try: ... except ValueError as exc: raise _http_from_value_error(exc) from None}.
     */
    private static <T> T valueErrors(Supplier<T> call) {
        try {
            return call.get();
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
    }

    // ------------------------------------------------------------------ expert_package_template

    /**
     * Python {@code POST /expert-package-templates} ({@code create_expert_package_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/expert-package-templates")
    public ResponseModel<Object> createExpertPackageTemplate(
            @Valid @RequestBody ExpertPackageTemplateCreateBody body) {
        return ok(valueErrors(() -> expertPackageTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /expert-package-templates} ({@code list_expert_package_templates}).
     *
     * @param params raw query parameters bound to {@code ExpertPackageTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/expert-package-templates")
    public ResponseModel<Object> listExpertPackageTemplates(@RequestParam MultiValueMap<String, String> params) {
        ExpertPackageTemplateListQuery query = support.bindQuery(params, ExpertPackageTemplateListQuery.class);
        return ok(valueErrors(() -> expertPackageTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /expert-package-templates/{template_id}} ({@code get_expert_package_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/expert-package-templates/{template_id}")
    public ResponseModel<Object> getExpertPackageTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<ExpertPackageTemplateOut> row = expertPackageTemplateSvc.get(templateId);
        return ok(orNotFound(row, EXPERT_PACKAGE_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /expert-package-templates/{template_id}} ({@code update_expert_package_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/expert-package-templates/{template_id}")
    public ResponseModel<Object> updateExpertPackageTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody ExpertPackageTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<ExpertPackageTemplateOut> row;
        try {
            row = expertPackageTemplateSvc.update(templateId, body);
        } catch (ExpertPackageTemplateConflict exc) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("code", "stale_template");
            detail.put("message", str(exc));
            throw httpError(409, detail, exc);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, EXPERT_PACKAGE_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /expert-package-templates/{template_id}} ({@code delete_expert_package_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/expert-package-templates/{template_id}")
    public ResponseModel<Object> deleteExpertPackageTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> expertPackageTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, EXPERT_PACKAGE_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ permissions_template

    /**
     * Python {@code POST /permissions-templates} ({@code create_permissions_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/permissions-templates")
    public ResponseModel<Object> createPermissionsTemplate(
            @Valid @RequestBody PermissionsTemplateCreateBody body) {
        return ok(valueErrors(() -> permissionsTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /permissions-templates} ({@code list_permissions_templates}).
     *
     * @param params raw query parameters bound to {@code PermissionsTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/permissions-templates")
    public ResponseModel<Object> listPermissionsTemplates(@RequestParam MultiValueMap<String, String> params) {
        PermissionsTemplateListQuery query = support.bindQuery(params, PermissionsTemplateListQuery.class);
        return ok(valueErrors(() -> permissionsTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /permissions-templates/{template_id}} ({@code get_permissions_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/permissions-templates/{template_id}")
    public ResponseModel<Object> getPermissionsTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<PermissionsTemplateOut> row = valueErrors(() -> permissionsTemplateSvc.get(templateId));
        return ok(orNotFound(row, PERMISSIONS_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /permissions-templates/{template_id}} ({@code update_permissions_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/permissions-templates/{template_id}")
    public ResponseModel<Object> updatePermissionsTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody PermissionsTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<PermissionsTemplateOut> row = valueErrors(() -> permissionsTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, PERMISSIONS_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /permissions-templates/{template_id}} ({@code delete_permissions_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/permissions-templates/{template_id}")
    public ResponseModel<Object> deletePermissionsTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> permissionsTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, PERMISSIONS_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ execution_guard_template

    /**
     * Python {@code POST /execution-guard-templates} ({@code create_execution_guard_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/execution-guard-templates")
    public ResponseModel<Object> createExecutionGuardTemplate(
            @Valid @RequestBody ExecutionGuardTemplateCreateBody body) {
        return ok(valueErrors(() -> executionGuardTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /execution-guard-templates} ({@code list_execution_guard_templates}).
     *
     * @param params raw query parameters bound to {@code ExecutionGuardTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/execution-guard-templates")
    public ResponseModel<Object> listExecutionGuardTemplates(@RequestParam MultiValueMap<String, String> params) {
        ExecutionGuardTemplateListQuery query = support.bindQuery(params, ExecutionGuardTemplateListQuery.class);
        return ok(valueErrors(() -> executionGuardTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /execution-guard-templates/{template_id}} ({@code get_execution_guard_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/execution-guard-templates/{template_id}")
    public ResponseModel<Object> getExecutionGuardTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<ExecutionGuardTemplateOut> row = valueErrors(() -> executionGuardTemplateSvc.get(templateId));
        return ok(orNotFound(row, EXECUTION_GUARD_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /execution-guard-templates/{template_id}} ({@code update_execution_guard_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/execution-guard-templates/{template_id}")
    public ResponseModel<Object> updateExecutionGuardTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody ExecutionGuardTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<ExecutionGuardTemplateOut> row = valueErrors(() -> executionGuardTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, EXECUTION_GUARD_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /execution-guard-templates/{template_id}} ({@code delete_execution_guard_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/execution-guard-templates/{template_id}")
    public ResponseModel<Object> deleteExecutionGuardTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> executionGuardTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, EXECUTION_GUARD_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ a2ui_template

    /**
     * Python {@code POST /a2ui-templates} ({@code create_a2ui_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/a2ui-templates")
    public ResponseModel<Object> createA2uiTemplate(
            @Valid @RequestBody A2uiTemplateCreateBody body) {
        return ok(valueErrors(() -> a2uiTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /a2ui-templates} ({@code list_a2ui_templates}).
     *
     * @param params raw query parameters bound to {@code A2uiTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/a2ui-templates")
    public ResponseModel<Object> listA2uiTemplates(@RequestParam MultiValueMap<String, String> params) {
        A2uiTemplateListQuery query = support.bindQuery(params, A2uiTemplateListQuery.class);
        return ok(valueErrors(() -> a2uiTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /a2ui-templates/{template_id}} ({@code get_a2ui_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/a2ui-templates/{template_id}")
    public ResponseModel<Object> getA2uiTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<A2uiTemplateOut> row = valueErrors(() -> a2uiTemplateSvc.get(templateId));
        return ok(orNotFound(row, A2UI_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /a2ui-templates/{template_id}} ({@code update_a2ui_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/a2ui-templates/{template_id}")
    public ResponseModel<Object> updateA2uiTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody A2uiTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<A2uiTemplateOut> row = valueErrors(() -> a2uiTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, A2UI_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /a2ui-templates/{template_id}} ({@code delete_a2ui_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/a2ui-templates/{template_id}")
    public ResponseModel<Object> deleteA2uiTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> a2uiTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, A2UI_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ recommendation_template

    /**
     * Python {@code POST /recommendation-templates} ({@code create_recommendation_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/recommendation-templates")
    public ResponseModel<Object> createRecommendationTemplate(
            @Valid @RequestBody RecommendationTemplateCreateBody body) {
        return ok(valueErrors(() -> recommendationTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /recommendation-templates} ({@code list_recommendation_templates}).
     *
     * @param params raw query parameters bound to {@code RecommendationTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/recommendation-templates")
    public ResponseModel<Object> listRecommendationTemplates(@RequestParam MultiValueMap<String, String> params) {
        RecommendationTemplateListQuery query = support.bindQuery(params, RecommendationTemplateListQuery.class);
        return ok(valueErrors(() -> recommendationTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /recommendation-templates/{template_id}} ({@code get_recommendation_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/recommendation-templates/{template_id}")
    public ResponseModel<Object> getRecommendationTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<RecommendationTemplateOut> row = valueErrors(() -> recommendationTemplateSvc.get(templateId));
        return ok(orNotFound(row, RECOMMENDATION_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /recommendation-templates/{template_id}} ({@code update_recommendation_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/recommendation-templates/{template_id}")
    public ResponseModel<Object> updateRecommendationTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody RecommendationTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<RecommendationTemplateOut> row = valueErrors(() -> recommendationTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, RECOMMENDATION_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /recommendation-templates/{template_id}} ({@code delete_recommendation_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/recommendation-templates/{template_id}")
    public ResponseModel<Object> deleteRecommendationTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> recommendationTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, RECOMMENDATION_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ advanced_config_template

    /**
     * Python {@code POST /advanced-config-templates} ({@code create_advanced_config_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/advanced-config-templates")
    public ResponseModel<Object> createAdvancedConfigTemplate(
            @Valid @RequestBody AdvancedConfigTemplateCreateBody body) {
        return ok(valueErrors(() -> advancedConfigTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /advanced-config-templates} ({@code list_advanced_config_templates}).
     *
     * @param params raw query parameters bound to {@code AdvancedConfigTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/advanced-config-templates")
    public ResponseModel<Object> listAdvancedConfigTemplates(@RequestParam MultiValueMap<String, String> params) {
        AdvancedConfigTemplateListQuery query = support.bindQuery(params, AdvancedConfigTemplateListQuery.class);
        return ok(valueErrors(() -> advancedConfigTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /advanced-config-templates/{template_id}} ({@code get_advanced_config_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/advanced-config-templates/{template_id}")
    public ResponseModel<Object> getAdvancedConfigTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<AdvancedConfigTemplateOut> row = valueErrors(() -> advancedConfigTemplateSvc.get(templateId));
        return ok(orNotFound(row, ADVANCED_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /advanced-config-templates/{template_id}} ({@code update_advanced_config_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/advanced-config-templates/{template_id}")
    public ResponseModel<Object> updateAdvancedConfigTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody AdvancedConfigTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<AdvancedConfigTemplateOut> row = valueErrors(() -> advancedConfigTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, ADVANCED_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /advanced-config-templates/{template_id}} ({@code delete_advanced_config_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/advanced-config-templates/{template_id}")
    public ResponseModel<Object> deleteAdvancedConfigTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> advancedConfigTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, ADVANCED_CONFIG_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ mcp_template

    /**
     * Python {@code POST /mcp-templates} ({@code create_mcp_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/mcp-templates")
    public ResponseModel<Object> createMcpTemplate(
            @Valid @RequestBody McpTemplateCreateBody body) {
        return ok(valueErrors(() -> mcpTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /mcp-templates} ({@code list_mcp_templates}).
     *
     * @param params raw query parameters bound to {@code McpTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/mcp-templates")
    public ResponseModel<Object> listMcpTemplates(@RequestParam MultiValueMap<String, String> params) {
        McpTemplateListQuery query = support.bindQuery(params, McpTemplateListQuery.class);
        return ok(valueErrors(() -> mcpTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /mcp-templates/{template_id}} ({@code get_mcp_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/mcp-templates/{template_id}")
    public ResponseModel<Object> getMcpTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<McpTemplateOut> row = valueErrors(() -> mcpTemplateSvc.get(templateId));
        return ok(orNotFound(row, MCP_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /mcp-templates/{template_id}} ({@code update_mcp_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/mcp-templates/{template_id}")
    public ResponseModel<Object> updateMcpTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody McpTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<McpTemplateOut> row = valueErrors(() -> mcpTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, MCP_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /mcp-templates/{template_id}} ({@code delete_mcp_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/mcp-templates/{template_id}")
    public ResponseModel<Object> deleteMcpTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> mcpTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, MCP_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ source_config_template

    /**
     * Python {@code POST /source-config-templates} ({@code create_source_config_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/source-config-templates")
    public ResponseModel<Object> createSourceConfigTemplate(
            @Valid @RequestBody SourceConfigTemplateCreateBody body) {
        return ok(valueErrors(() -> sourceConfigTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /source-config-templates} ({@code list_source_config_templates}).
     *
     * @param params raw query parameters bound to {@code SourceConfigTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/source-config-templates")
    public ResponseModel<Object> listSourceConfigTemplates(@RequestParam MultiValueMap<String, String> params) {
        SourceConfigTemplateListQuery query = support.bindQuery(params, SourceConfigTemplateListQuery.class);
        return ok(valueErrors(() -> sourceConfigTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /source-config-templates/{template_id}} ({@code get_source_config_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/source-config-templates/{template_id}")
    public ResponseModel<Object> getSourceConfigTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<SourceConfigTemplateOut> row = valueErrors(() -> sourceConfigTemplateSvc.get(templateId));
        return ok(orNotFound(row, SOURCE_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /source-config-templates/{template_id}} ({@code update_source_config_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/source-config-templates/{template_id}")
    public ResponseModel<Object> updateSourceConfigTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody SourceConfigTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<SourceConfigTemplateOut> row = valueErrors(() -> sourceConfigTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, SOURCE_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /source-config-templates/{template_id}} ({@code delete_source_config_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/source-config-templates/{template_id}")
    public ResponseModel<Object> deleteSourceConfigTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> sourceConfigTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, SOURCE_CONFIG_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ react_template

    /**
     * Python {@code POST /react-templates} ({@code create_react_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/react-templates")
    public ResponseModel<Object> createReactTemplate(
            @Valid @RequestBody ReactTemplateCreateBody body) {
        return ok(valueErrors(() -> reactTemplateSvc.create(body)));
    }

    /**
     * Python {@code GET /react-templates} ({@code list_react_templates}).
     *
     * @param params raw query parameters bound to {@code ReactTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/react-templates")
    public ResponseModel<Object> listReactTemplates(@RequestParam MultiValueMap<String, String> params) {
        ReactTemplateListQuery query = support.bindQuery(params, ReactTemplateListQuery.class);
        return ok(valueErrors(() -> reactTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /react-templates/{template_id}} ({@code get_react_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/react-templates/{template_id}")
    public ResponseModel<Object> getReactTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<ReactTemplateOut> row = valueErrors(() -> reactTemplateSvc.get(templateId));
        return ok(orNotFound(row, REACT_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /react-templates/{template_id}} ({@code update_react_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/react-templates/{template_id}")
    public ResponseModel<Object> updateReactTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody ReactTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<ReactTemplateOut> row = valueErrors(() -> reactTemplateSvc.update(templateId, body));
        return ok(orNotFound(row, REACT_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /react-templates/{template_id}} ({@code delete_react_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/react-templates/{template_id}")
    public ResponseModel<Object> deleteReactTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> reactTemplateSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, REACT_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ service_config_template

    /**
     * Python {@code POST /service-config-templates} ({@code create_service_config_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/service-config-templates")
    public ResponseModel<Object> createServiceConfigTemplate(
            @Valid @RequestBody ServiceConfigTemplateCreateBody body) {
        return ok(valueErrors(() -> serviceConfigTemplateSvc.create(body)));
    }

    /**
     * Python {@code POST /service-config-templates/import} ({@code import_service_config_templates}).
     *
     * @param body import body ({@code templates}, at least one)
     * @return the saved templates
     */
    @PostMapping("/service-config-templates/import")
    public ResponseModel<Object> importServiceConfigTemplates(
            @Valid @RequestBody ServiceConfigTemplateImportBody body) {
        List<ServiceConfigTemplateOut> saved =
                valueErrors(() -> serviceConfigTemplateSvc.importTemplates(body.templates()));
        return ok(new ArrayList<Object>(saved));
    }

    /**
     * Python {@code GET /service-config-templates} ({@code list_service_config_templates}).
     *
     * @param params raw query parameters bound to {@code ServiceConfigTemplateListQuery}
     * @return the page of templates
     */
    @GetMapping("/service-config-templates")
    public ResponseModel<Object> listServiceConfigTemplates(@RequestParam MultiValueMap<String, String> params) {
        ServiceConfigTemplateListQuery query = support.bindQuery(params, ServiceConfigTemplateListQuery.class);
        return ok(valueErrors(() -> serviceConfigTemplateSvc.listTemplates(query)));
    }

    /**
     * Python {@code GET /service-config-templates/{template_id}} ({@code get_service_config_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/service-config-templates/{template_id}")
    public ResponseModel<Object> getServiceConfigTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<ServiceConfigTemplateOut> row = valueErrors(() -> serviceConfigTemplateSvc.get(templateId));
        return ok(orNotFound(row, SERVICE_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /service-config-templates/{template_id}} ({@code update_service_config_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/service-config-templates/{template_id}")
    public ResponseModel<Object> updateServiceConfigTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody ServiceConfigTemplateUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<ServiceConfigTemplateOut> row;
        try {
            row = serviceConfigTemplateSvc.update(templateId, body);
        } catch (TemplateInUseError exc) {
            throw httpError(400, templateInUseDetail(exc));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, SERVICE_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /service-config-templates/{template_id}} ({@code delete_service_config_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/service-config-templates/{template_id}")
    public ResponseModel<Object> deleteServiceConfigTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted;
        try {
            deleted = serviceConfigTemplateSvc.delete(templateId);
        } catch (TemplateInUseError exc) {
            throw httpError(400, templateInUseDetail(exc));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!deleted) {
            throw httpError(404, SERVICE_CONFIG_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }

    // ------------------------------------------------------------------ service_config_container (container templates)

    /**
     * Python {@code POST /container-templates} ({@code create_container_template}).
     *
     * @param body create body
     * @return the created template
     */
    @PostMapping("/container-templates")
    public ResponseModel<Object> createContainerTemplate(
            @Valid @RequestBody ServiceConfigContainerCreateBody body) {
        return ok(valueErrors(() -> serviceConfigContainerSvc.create(body)));
    }

    /**
     * Python {@code GET /container-templates} ({@code list_container_templates}).
     *
     * @param params raw query parameters bound to {@code ServiceConfigContainerListQuery}
     * @return the page of templates
     */
    @GetMapping("/container-templates")
    public ResponseModel<Object> listContainerTemplates(@RequestParam MultiValueMap<String, String> params) {
        ServiceConfigContainerListQuery query = support.bindQuery(params, ServiceConfigContainerListQuery.class);
        return ok(valueErrors(() -> serviceConfigContainerSvc.listContainers(query)));
    }

    /**
     * Python {@code GET /container-templates/{template_id}} ({@code get_container_template}).
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/container-templates/{template_id}")
    public ResponseModel<Object> getContainerTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        Optional<ServiceConfigContainerOut> row = valueErrors(() -> serviceConfigContainerSvc.get(templateId));
        return ok(orNotFound(row, CONTAINER_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code PATCH /container-templates/{template_id}} ({@code update_container_template}).
     *
     * @param templateId template id
     * @param body partial update body
     * @return the updated template
     */
    @PatchMapping("/container-templates/{template_id}")
    public ResponseModel<Object> updateContainerTemplate(@PathVariable("template_id") String templateId,
            @Valid @RequestBody ServiceConfigContainerUpdateBody body) {
        checkTemplateId("template_id", templateId);
        Optional<ServiceConfigContainerOut> row = valueErrors(() -> serviceConfigContainerSvc.update(templateId, body));
        return ok(orNotFound(row, CONTAINER_TEMPLATE_NOT_FOUND));
    }

    /**
     * Python {@code DELETE /container-templates/{template_id}} ({@code delete_container_template}).
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/container-templates/{template_id}")
    public ResponseModel<Object> deleteContainerTemplate(@PathVariable("template_id") String templateId) {
        checkTemplateId("template_id", templateId);
        boolean deleted = valueErrors(() -> serviceConfigContainerSvc.delete(templateId));
        if (!deleted) {
            throw httpError(404, CONTAINER_TEMPLATE_NOT_FOUND);
        }
        return ok(TemplateRouterSupport.deleted(templateId));
    }
}
