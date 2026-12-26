/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.checkTemplateId;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.deleted;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.httpError;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.httpFromValueError;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.ok;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.orNotFound;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.str;
import static com.openjiuwen.manager.server.routers.TemplateRouterSupport.templateInUseDetail;

import com.openjiuwen.manager.server.core.template.A2ADiscoveryError;
import com.openjiuwen.manager.server.core.template.A2ADiscoverySettingsService;
import com.openjiuwen.manager.server.core.template.A2AAccessPolicyTemplateService;
import com.openjiuwen.manager.server.core.template.A2AOutboundTemplateService;
import com.openjiuwen.manager.server.core.template.A2aDiscovery;
import com.openjiuwen.manager.server.core.template.AgentTemplateService;
import com.openjiuwen.manager.server.core.template.EmbeddingTemplateService;
import com.openjiuwen.manager.server.core.template.ExtensionConfigTemplateService;
import com.openjiuwen.manager.server.core.template.ModelTemplateNameDuplicated;
import com.openjiuwen.manager.server.core.template.ModelTemplateService;
import com.openjiuwen.manager.server.core.template.SkillPrebuiltTemplateService;
import com.openjiuwen.manager.server.core.template.TemplateInUseError;
import com.openjiuwen.manager.server.core.template.TemplateMutationBusy;
import com.openjiuwen.manager.server.core.template.TemplateMutationTimeout;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.A2AConfirmRevisionBody;
import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundDiscoveryBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.AgentTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AgentTemplateListQuery;
import com.openjiuwen.manager.server.schemas.AgentTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateListQuery;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateConnectionTestBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ModelTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateListQuery;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.validation.Valid;

import org.springframework.util.MultiValueMap;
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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/routers/template_routers.py.
 *
 * <p>Template CRUD API, first half of the Python router module (in file order): A2A discovery settings,
 * A2A outbound templates, A2A access policies, agent templates, model templates, embedding templates,
 * extension config templates and skill prebuilt templates. The second half (expert package templates
 * onwards) is served by {@code TemplateRoutersPart2}; shared helpers live in {@link TemplateRouterSupport}.
 *
 * <p>Python mounts {@code templates_router} (which includes {@code a2a_templates_router}) under
 * {@code /api/v1} inside the admin subtree ({@code get_current_user} + {@code require_admin}, see
 * manager_server/routers/register.py); {@code a2a_templates_router} repeats {@code require_admin}, which is
 * the same check. The guard runs in a {@link ModelAttribute} method, which Spring MVC invokes before the
 * handler arguments are bound and validated, so 401/403 wins over 422 as in FastAPI.
 *
 * <p>The agent template collection is declared with a trailing slash ({@code /agent-templates/}) only. The
 * Python app is created with {@code redirect_slashes=False} (manager_server/app.py), so a request to
 * {@code /agent-templates} matches no route and gets the plain 404 {@code {"detail": "Not Found"}} before any
 * guard runs; Spring MVC (no trailing-slash matching) behaves the same, so no extra mapping exists here.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class TemplateRouters {
    private static final String A2A_OUTBOUND_NOT_FOUND = "a2a outbound template not found";

    private static final String A2A_POLICY_NOT_FOUND = "a2a access policy not found";

    private static final String AGENT_TEMPLATE_NOT_FOUND = "agent_template not found";

    private static final String MODEL_TEMPLATE_NOT_FOUND = "model template not found";

    private static final String EMBEDDING_TEMPLATE_NOT_FOUND = "embedding template not found";

    private static final String EXTENSION_CONFIG_TEMPLATE_NOT_FOUND = "extension config template not found";

    private static final String TEMPLATE_ID = "template_id";

    private static final String POLICY_ID = "policy_id";

    private final AuthGuards authGuards;

    private final TemplateRouterSupport support;

    private final Services services;

    /**
     * Template services used by this controller (Python creates them per request from the DB handler).
     *
     * @param handler shared DB handler (passed to module-level discovery functions)
     * @param a2aDiscovery A2A discovery functions (Python module {@code a2a_discovery})
     * @param a2aDiscoverySettings A2A discovery settings service
     * @param a2aOutbound A2A outbound template service
     * @param a2aAccessPolicy A2A access policy template service
     * @param agentTemplate agent template service
     * @param modelTemplate model template service
     * @param embeddingTemplate embedding template service
     * @param extensionConfigTemplate extension config template service
     * @param skillPrebuiltTemplate skill prebuilt template service
     */
    public record Services(
            DbHandler handler,
            A2aDiscovery a2aDiscovery,
            A2ADiscoverySettingsService a2aDiscoverySettings,
            A2AOutboundTemplateService a2aOutbound,
            A2AAccessPolicyTemplateService a2aAccessPolicy,
            AgentTemplateService agentTemplate,
            ModelTemplateService modelTemplate,
            EmbeddingTemplateService embeddingTemplate,
            ExtensionConfigTemplateService extensionConfigTemplate,
            SkillPrebuiltTemplateService skillPrebuiltTemplate) {
    }

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param support shared template router helpers
     * @param handler shared DB handler
     * @param a2aDiscovery A2A discovery functions
     * @param a2aDiscoverySettings A2A discovery settings service
     * @param a2aOutbound A2A outbound template service
     * @param a2aAccessPolicy A2A access policy template service
     * @param agentTemplate agent template service
     * @param modelTemplate model template service
     * @param embeddingTemplate embedding template service
     * @param extensionConfigTemplate extension config template service
     * @param skillPrebuiltTemplate skill prebuilt template service
     */
    public TemplateRouters(
            AuthGuards authGuards,
            TemplateRouterSupport support,
            DbHandler handler,
            A2aDiscovery a2aDiscovery,
            A2ADiscoverySettingsService a2aDiscoverySettings,
            A2AOutboundTemplateService a2aOutbound,
            A2AAccessPolicyTemplateService a2aAccessPolicy,
            AgentTemplateService agentTemplate,
            ModelTemplateService modelTemplate,
            EmbeddingTemplateService embeddingTemplate,
            ExtensionConfigTemplateService extensionConfigTemplate,
            SkillPrebuiltTemplateService skillPrebuiltTemplate) {
        this.authGuards = authGuards;
        this.support = support;
        this.services = new Services(handler, a2aDiscovery, a2aDiscoverySettings, a2aOutbound, a2aAccessPolicy,
                agentTemplate, modelTemplate, embeddingTemplate, extensionConfigTemplate, skillPrebuiltTemplate);
    }

    /**
     * Admin subtree guard of register.py: {@code get_current_user} then {@code require_admin} (which depends
     * on {@code require_manager_surface}).
     *
     * @param authorization the {@code Authorization} header, may be absent
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization) {
        var user = authGuards.getCurrentUser(authorization);
        authGuards.requireAdmin(authGuards.requireManagerSurface(user));
    }

    // ------------------------------------------------------------------ a2a_outbound_template

    /**
     * {@code GET /api/v1/a2a-discovery-settings}.
     *
     * @return the discovery settings
     */
    @GetMapping("/a2a-discovery-settings")
    public ResponseModel<Object> getA2aDiscoverySettings() {
        A2ADiscoverySettingsBody data = services.a2aDiscoverySettings().get();
        return ok(data.modelDump(false, false));
    }

    /**
     * {@code PUT /api/v1/a2a-discovery-settings}: saves the settings, disables outbound templates that the new
     * settings no longer allow and syncs the settings to the Gateways. Any failure of the last two steps
     * yields 502 after the settings are saved.
     *
     * @param body new settings
     * @return the stored settings
     */
    @PutMapping("/a2a-discovery-settings")
    public ResponseModel<Object> updateA2aDiscoverySettings(@Valid @RequestBody A2ADiscoverySettingsBody body) {
        A2ADiscoverySettingsService service = services.a2aDiscoverySettings();
        A2ADiscoverySettingsBody data = service.update(body);
        RuntimeException firstError = null;
        try {
            services.a2aOutbound().disableDisallowed(data);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": collect and keep going so the Gateway sync still runs.
            firstError = exc;
        }
        try {
            service.sync(data);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": collect, reported below as 502.
            if (firstError == null) {
                firstError = exc;
            }
        }
        if (firstError != null) {
            throw httpError(502,
                    "Network settings saved, but Gateway synchronization is incomplete. Save again to retry.",
                    firstError);
        }
        return ok(data.modelDump(false, false));
    }

    /**
     * {@code POST /api/v1/a2a-outbound-templates}: registers a server-discovered A2A Agent candidate.
     *
     * @param body candidate registration
     * @return the created template
     */
    @PostMapping("/a2a-outbound-templates")
    public ResponseModel<Object> createA2aOutboundTemplate(@Valid @RequestBody A2AOutboundTemplateCreateBody body) {
        Object data;
        try {
            data = services.a2aOutbound().create(body);
        } catch (IllegalArgumentException exc) {
            // A2ADiscoveryError is a ValueError subclass in Python; both map to 400 str(exc).
            throw httpError(400, str(exc), exc);
        }
        return ok(data);
    }

    /**
     * {@code POST /api/v1/a2a-outbound-discoveries}: fetches an Agent Card and stores a discovery candidate.
     *
     * @param body discovery URL and optional card path
     * @return the candidate
     */
    @PostMapping("/a2a-outbound-discoveries")
    public ResponseModel<Object> discoverA2aOutboundTemplate(@Valid @RequestBody A2AOutboundDiscoveryBody body) {
        Map<String, Object> data;
        try {
            data = services.a2aDiscovery().createCandidate(services.handler(), body.url(), body.cardPath());
        } catch (A2ADiscoveryError exc) {
            throw httpError(400, discoveryDetail(exc), exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/a2a-outbound-templates}.
     *
     * @param params query parameters of {@code A2AOutboundTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/a2a-outbound-templates")
    public ResponseModel<Object> listA2aOutboundTemplates(@RequestParam MultiValueMap<String, String> params) {
        A2AOutboundTemplateListQuery query = support.bindQuery(params, A2AOutboundTemplateListQuery.class);
        return ok(services.a2aOutbound().listTemplates(query));
    }

    /**
     * {@code GET /api/v1/a2a-outbound-templates/{template_id}/edit}.
     *
     * @param templateId template id
     * @return the editable view of the template
     */
    @GetMapping("/a2a-outbound-templates/{template_id}/edit")
    public ResponseModel<Object> editA2aOutboundTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        return ok(orNotFound(services.a2aOutbound().getForEdit(templateId), A2A_OUTBOUND_NOT_FOUND));
    }

    /**
     * {@code GET /api/v1/a2a-outbound-templates/{template_id}}.
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/a2a-outbound-templates/{template_id}")
    public ResponseModel<Object> getA2aOutboundTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        return ok(orNotFound(services.a2aOutbound().get(templateId), A2A_OUTBOUND_NOT_FOUND));
    }

    /**
     * {@code PATCH /api/v1/a2a-outbound-templates/{template_id}}. Service errors are not mapped here, as in
     * Python.
     *
     * @param templateId template id
     * @param body fields to change
     * @return the updated template
     */
    @PatchMapping("/a2a-outbound-templates/{template_id}")
    public ResponseModel<Object> updateA2aOutboundTemplate(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody A2AOutboundTemplateUpdateBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        return ok(orNotFound(services.a2aOutbound().update(templateId, body), A2A_OUTBOUND_NOT_FOUND));
    }

    /**
     * {@code DELETE /api/v1/a2a-outbound-templates/{template_id}}.
     *
     * @param templateId template id
     * @return {@code {"deleted": true}}
     */
    @DeleteMapping("/a2a-outbound-templates/{template_id}")
    public ResponseModel<Object> deleteA2aOutboundTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        boolean removed;
        try {
            removed = services.a2aOutbound().delete(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw httpError(404, A2A_OUTBOUND_NOT_FOUND);
        }
        return ok(deleted());
    }

    /**
     * {@code POST /api/v1/a2a-outbound-templates/{template_id}:refresh}: re-fetches the Agent Card.
     *
     * @param templateId template id
     * @return the refreshed template
     */
    @PostMapping("/a2a-outbound-templates/{template_id}:refresh")
    public ResponseModel<Object> refreshA2aOutboundTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.a2aOutbound().refresh(templateId);
        } catch (A2ADiscoveryError exc) {
            throw httpError(400, discoveryDetail(exc), exc);
        }
        return ok(orNotFound(row, A2A_OUTBOUND_NOT_FOUND));
    }

    /**
     * {@code POST /api/v1/a2a-outbound-templates/{template_id}:confirm-revision}: accepts or rejects a pending
     * Agent Card revision.
     *
     * @param templateId template id
     * @param body the decision
     * @return the updated template
     */
    @PostMapping("/a2a-outbound-templates/{template_id}:confirm-revision")
    public ResponseModel<Object> confirmA2aOutboundTemplateRevision(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody A2AConfirmRevisionBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.a2aOutbound().confirmRevision(templateId, body.accept());
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, A2A_OUTBOUND_NOT_FOUND));
    }

    // ------------------------------------------------------------------ a2a_access_policy_template

    /**
     * {@code POST /api/v1/a2a-access-policies}.
     *
     * @param body new policy
     * @return the created policy
     */
    @PostMapping("/a2a-access-policies")
    public ResponseModel<Object> createA2aAccessPolicy(@Valid @RequestBody A2AAccessPolicyTemplateCreateBody body) {
        Object data;
        try {
            data = services.a2aAccessPolicy().create(body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/a2a-access-policies}.
     *
     * @param params query parameters of {@code A2AAccessPolicyTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/a2a-access-policies")
    public ResponseModel<Object> listA2aAccessPolicies(@RequestParam MultiValueMap<String, String> params) {
        A2AAccessPolicyTemplateListQuery query = support.bindQuery(params, A2AAccessPolicyTemplateListQuery.class);
        return ok(services.a2aAccessPolicy().listTemplates(query));
    }

    /**
     * {@code GET /api/v1/a2a-access-policies/{policy_id}}.
     *
     * @param policyId policy id
     * @return the policy
     */
    @GetMapping("/a2a-access-policies/{policy_id}")
    public ResponseModel<Object> getA2aAccessPolicy(@PathVariable(POLICY_ID) String policyId) {
        checkTemplateId(POLICY_ID, policyId);
        return ok(orNotFound(services.a2aAccessPolicy().get(policyId), A2A_POLICY_NOT_FOUND));
    }

    /**
     * {@code PATCH /api/v1/a2a-access-policies/{policy_id}}.
     *
     * @param policyId policy id
     * @param body fields to change
     * @return the updated policy
     */
    @PatchMapping("/a2a-access-policies/{policy_id}")
    public ResponseModel<Object> updateA2aAccessPolicy(
            @PathVariable(POLICY_ID) String policyId,
            @Valid @RequestBody A2AAccessPolicyTemplateUpdateBody body) {
        checkTemplateId(POLICY_ID, policyId);
        Optional<?> row;
        try {
            row = services.a2aAccessPolicy().update(policyId, body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, A2A_POLICY_NOT_FOUND));
    }

    /**
     * {@code DELETE /api/v1/a2a-access-policies/{policy_id}}.
     *
     * @param policyId policy id
     * @return {@code {"deleted": true}}
     */
    @DeleteMapping("/a2a-access-policies/{policy_id}")
    public ResponseModel<Object> deleteA2aAccessPolicy(@PathVariable(POLICY_ID) String policyId) {
        checkTemplateId(POLICY_ID, policyId);
        boolean removed;
        try {
            removed = services.a2aAccessPolicy().delete(policyId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw httpError(404, A2A_POLICY_NOT_FOUND);
        }
        return ok(deleted());
    }

    // ------------------------------------------------------------------ agent_template

    /**
     * {@code GET /api/v1/agent-templates/}.
     *
     * @param params query parameters of {@code AgentTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/agent-templates/")
    public ResponseModel<Object> listAgentTemplates(@RequestParam MultiValueMap<String, String> params) {
        AgentTemplateListQuery query = support.bindQuery(params, AgentTemplateListQuery.class);
        return ok(services.agentTemplate().list(query));
    }

    /**
     * {@code POST /api/v1/agent-templates/}.
     *
     * @param body new agent template
     * @return the created template
     */
    @PostMapping("/agent-templates/")
    public ResponseModel<Object> createAgentTemplate(@Valid @RequestBody AgentTemplateCreateBody body) {
        try {
            return ok(services.agentTemplate().create(body));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
    }

    /**
     * {@code GET /api/v1/agent-templates/{template_id}}.
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/agent-templates/{template_id}")
    public ResponseModel<Object> getAgentTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        return ok(orNotFound(services.agentTemplate().get(templateId), AGENT_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code PATCH /api/v1/agent-templates/{template_id}}.
     *
     * @param templateId template id
     * @param body fields to change
     * @return the updated template
     */
    @PatchMapping("/agent-templates/{template_id}")
    public ResponseModel<Object> updateAgentTemplate(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody AgentTemplateUpdateBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<Map<String, Object>> row;
        try {
            row = services.agentTemplate().update(templateId, body);
        } catch (TemplateMutationBusy exc) {
            throw httpError(409, busyDetail(exc));
        } catch (TemplateMutationTimeout exc) {
            throw httpError(502, str(exc));
        } catch (TemplateInUseError exc) {
            throw httpError(400, templateInUseDetail(exc));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, AGENT_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code DELETE /api/v1/agent-templates/{template_id}}.
     *
     * @param templateId template id
     * @return {@code {"deleted": true}}
     */
    @DeleteMapping("/agent-templates/{template_id}")
    public ResponseModel<Object> deleteAgentTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        boolean removed;
        try {
            removed = services.agentTemplate().delete(templateId);
        } catch (TemplateMutationBusy exc) {
            throw httpError(409, busyDetail(exc));
        } catch (TemplateMutationTimeout exc) {
            throw httpError(502, str(exc));
        } catch (TemplateInUseError exc) {
            throw httpError(400, templateInUseDetail(exc));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw httpError(404, AGENT_TEMPLATE_NOT_FOUND);
        }
        return ok(deleted());
    }

    // ------------------------------------------------------------------ model_template

    /**
     * {@code POST /api/v1/model-templates}.
     *
     * @param body new model template
     * @return the created template
     */
    @PostMapping("/model-templates")
    public ResponseModel<Object> createModelTemplate(@Valid @RequestBody ModelTemplateCreateBody body) {
        Object data;
        try {
            data = services.modelTemplate().create(body);
        } catch (ModelTemplateNameDuplicated exc) {
            throw httpError(409, nameDuplicatedDetail(exc));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code POST /api/v1/model-templates/test-connection}: probes API base / key with the current form draft
     * (no need to save first).
     *
     * @param body the draft connection fields
     * @return the probe result
     */
    @PostMapping("/model-templates/test-connection")
    public ResponseModel<Object> testModelTemplateConnectionDraft(
            @Valid @RequestBody ModelTemplateConnectionTestBody body) {
        return ok(services.modelTemplate().testConnectionDraft(body));
    }

    /**
     * {@code GET /api/v1/model-templates}.
     *
     * @param params query parameters of {@code ModelTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/model-templates")
    public ResponseModel<Object> listModelTemplates(@RequestParam MultiValueMap<String, String> params) {
        ModelTemplateListQuery query = support.bindQuery(params, ModelTemplateListQuery.class);
        Object data;
        try {
            data = services.modelTemplate().listTemplates(query);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/model-templates/{template_id}}.
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/model-templates/{template_id}")
    public ResponseModel<Object> getModelTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.modelTemplate().get(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, MODEL_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code PATCH /api/v1/model-templates/{template_id}}.
     *
     * @param templateId template id
     * @param body fields to change
     * @return the updated template
     */
    @PatchMapping("/model-templates/{template_id}")
    public ResponseModel<Object> updateModelTemplate(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody ModelTemplateUpdateBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.modelTemplate().update(templateId, body);
        } catch (ModelTemplateNameDuplicated exc) {
            throw httpError(409, nameDuplicatedDetail(exc));
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, MODEL_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code DELETE /api/v1/model-templates/{template_id}}.
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/model-templates/{template_id}")
    public ResponseModel<Object> deleteModelTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        boolean removed;
        try {
            removed = services.modelTemplate().delete(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw httpError(404, MODEL_TEMPLATE_NOT_FOUND);
        }
        return ok(deleted(templateId));
    }

    /**
     * {@code POST /api/v1/model-templates/{template_id}/test-connection}: probes API base / key connectivity
     * of a saved template.
     *
     * @param templateId template id
     * @return the probe result
     */
    @PostMapping("/model-templates/{template_id}/test-connection")
    public ResponseModel<Object> testModelTemplateConnection(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        return ok(orNotFound(services.modelTemplate().testConnection(templateId), MODEL_TEMPLATE_NOT_FOUND));
    }

    // ------------------------------------------------------------------ embedding_template

    /**
     * {@code POST /api/v1/embedding-templates}.
     *
     * @param body new embedding template
     * @return the created template
     */
    @PostMapping("/embedding-templates")
    public ResponseModel<Object> createEmbeddingTemplate(@Valid @RequestBody EmbeddingTemplateCreateBody body) {
        Object data;
        try {
            data = services.embeddingTemplate().create(body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/embedding-templates}.
     *
     * @param params query parameters of {@code EmbeddingTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/embedding-templates")
    public ResponseModel<Object> listEmbeddingTemplates(@RequestParam MultiValueMap<String, String> params) {
        EmbeddingTemplateListQuery query = support.bindQuery(params, EmbeddingTemplateListQuery.class);
        Object data;
        try {
            data = services.embeddingTemplate().listTemplates(query);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/embedding-templates/{template_id}}.
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/embedding-templates/{template_id}")
    public ResponseModel<Object> getEmbeddingTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.embeddingTemplate().get(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, EMBEDDING_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code PATCH /api/v1/embedding-templates/{template_id}}.
     *
     * @param templateId template id
     * @param body fields to change
     * @return the updated template
     */
    @PatchMapping("/embedding-templates/{template_id}")
    public ResponseModel<Object> updateEmbeddingTemplate(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody EmbeddingTemplateUpdateBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.embeddingTemplate().update(templateId, body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, EMBEDDING_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code DELETE /api/v1/embedding-templates/{template_id}}.
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/embedding-templates/{template_id}")
    public ResponseModel<Object> deleteEmbeddingTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        boolean removed;
        try {
            removed = services.embeddingTemplate().delete(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw httpError(404, EMBEDDING_TEMPLATE_NOT_FOUND);
        }
        return ok(deleted(templateId));
    }

    // ------------------------------------------------------------------ extension_config_template

    /**
     * {@code POST /api/v1/extension-config-templates}.
     *
     * @param body new extension config template
     * @return the created template
     */
    @PostMapping("/extension-config-templates")
    public ResponseModel<Object> createExtensionConfigTemplate(
            @Valid @RequestBody ExtensionConfigTemplateCreateBody body) {
        Object data;
        try {
            data = services.extensionConfigTemplate().create(body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/extension-config-templates}.
     *
     * @param params query parameters of {@code ExtensionConfigTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/extension-config-templates")
    public ResponseModel<Object> listExtensionConfigTemplates(@RequestParam MultiValueMap<String, String> params) {
        ExtensionConfigTemplateListQuery query = support.bindQuery(params, ExtensionConfigTemplateListQuery.class);
        Object data;
        try {
            data = services.extensionConfigTemplate().listTemplates(query);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/extension-config-templates/{template_id}}.
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/extension-config-templates/{template_id}")
    public ResponseModel<Object> getExtensionConfigTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.extensionConfigTemplate().get(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, EXTENSION_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code PATCH /api/v1/extension-config-templates/{template_id}}.
     *
     * @param templateId template id
     * @param body fields to change
     * @return the updated template
     */
    @PatchMapping("/extension-config-templates/{template_id}")
    public ResponseModel<Object> updateExtensionConfigTemplate(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody ExtensionConfigTemplateUpdateBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.extensionConfigTemplate().update(templateId, body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(orNotFound(row, EXTENSION_CONFIG_TEMPLATE_NOT_FOUND));
    }

    /**
     * {@code DELETE /api/v1/extension-config-templates/{template_id}}.
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/extension-config-templates/{template_id}")
    public ResponseModel<Object> deleteExtensionConfigTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        boolean removed;
        try {
            removed = services.extensionConfigTemplate().delete(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw httpError(404, EXTENSION_CONFIG_TEMPLATE_NOT_FOUND);
        }
        return ok(deleted(templateId));
    }

    // ------------------------------------------------------------------ skill_prebuilt_template

    /**
     * {@code POST /api/v1/skill-prebuilt-templates}.
     *
     * @param body new skill prebuilt template
     * @return the created template
     */
    @PostMapping("/skill-prebuilt-templates")
    public ResponseModel<Object> createSkillPrebuiltTemplate(
            @Valid @RequestBody SkillPrebuiltTemplateCreateBody body) {
        Object data;
        try {
            data = services.skillPrebuiltTemplate().create(body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/skill-prebuilt-templates}.
     *
     * @param params query parameters of {@code SkillPrebuiltTemplateListQuery}
     * @return the paged list
     */
    @GetMapping("/skill-prebuilt-templates")
    public ResponseModel<Object> listSkillPrebuiltTemplates(@RequestParam MultiValueMap<String, String> params) {
        SkillPrebuiltTemplateListQuery query = support.bindQuery(params, SkillPrebuiltTemplateListQuery.class);
        Object data;
        try {
            data = services.skillPrebuiltTemplate().listTemplates(query);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/skill-prebuilt-templates/{template_id}}; a missing template is the localized
     * {@code skill_prebuilt_template_not_found} error with status 404.
     *
     * @param templateId template id
     * @return the template
     */
    @GetMapping("/skill-prebuilt-templates/{template_id}")
    public ResponseModel<Object> getSkillPrebuiltTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.skillPrebuiltTemplate().get(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(row.orElseThrow(TemplateRouters::skillPrebuiltNotFound));
    }

    /**
     * {@code PATCH /api/v1/skill-prebuilt-templates/{template_id}}.
     *
     * @param templateId template id
     * @param body fields to change
     * @return the updated template
     */
    @PatchMapping("/skill-prebuilt-templates/{template_id}")
    public ResponseModel<Object> updateSkillPrebuiltTemplate(
            @PathVariable(TEMPLATE_ID) String templateId,
            @Valid @RequestBody SkillPrebuiltTemplateUpdateBody body) {
        checkTemplateId(TEMPLATE_ID, templateId);
        Optional<?> row;
        try {
            row = services.skillPrebuiltTemplate().update(templateId, body);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        return ok(row.orElseThrow(TemplateRouters::skillPrebuiltNotFound));
    }

    /**
     * {@code DELETE /api/v1/skill-prebuilt-templates/{template_id}}.
     *
     * @param templateId template id
     * @return {@code {"deleted": true, "template_id": ...}}
     */
    @DeleteMapping("/skill-prebuilt-templates/{template_id}")
    public ResponseModel<Object> deleteSkillPrebuiltTemplate(@PathVariable(TEMPLATE_ID) String templateId) {
        checkTemplateId(TEMPLATE_ID, templateId);
        boolean removed;
        try {
            removed = services.skillPrebuiltTemplate().delete(templateId);
        } catch (IllegalArgumentException exc) {
            throw httpFromValueError(exc);
        }
        if (!removed) {
            throw skillPrebuiltNotFound();
        }
        return ok(deleted(templateId));
    }

    // ------------------------------------------------------------------ helpers

    /** Python {@code {"code": exc.code, "message": exc.summary}} of an {@code A2ADiscoveryError}. */
    private static Map<String, Object> discoveryDetail(A2ADiscoveryError exc) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", exc.getCode());
        detail.put("message", exc.getSummary());
        return detail;
    }

    /** Python {@code {"code": exc.code, "message": str(exc)}} of a {@code TemplateMutationBusy}. */
    private static Map<String, Object> busyDetail(TemplateMutationBusy exc) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", exc.getCode());
        detail.put("message", str(exc));
        return detail;
    }

    /** Python {@code {"code": "model_template_name_duplicated", "message": str(exc)}}. */
    private static Map<String, Object> nameDuplicatedDetail(ModelTemplateNameDuplicated exc) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", "model_template_name_duplicated");
        detail.put("message", str(exc));
        return detail;
    }

    /** Python {@code AppError(ErrorCodes.SKILL_PREBUILT_TEMPLATE_NOT_FOUND, status_code=404)}. */
    private static AppError skillPrebuiltNotFound() {
        return new AppError(ErrorCodes.SKILL_PREBUILT_TEMPLATE_NOT_FOUND, 404);
    }
}
