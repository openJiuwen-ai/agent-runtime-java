/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.quota.TeamQuotaPolicyService;
import com.openjiuwen.manager.server.core.quota.TeamSwarmflowPolicyService;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicyService;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaUsageService;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.SwarmflowConfig;
import com.openjiuwen.manager.server.schemas.TeamQuotaPolicyUpsertBody;
import com.openjiuwen.manager.server.schemas.TeamSwarmflowPolicyUpsertBody;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaEffectiveQuery;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyCreateBody;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyListQuery;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyPatchBody;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaUsageListQuery;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/routers/quota_routers.py.
 *
 * <p>Quota API: per-instance workspace quota policies and usage, team quota policies and usage, team swarmflow
 * policies.
 *
 * <p>Python mounts {@code quota_router} under {@code /api/v1/instances} inside the {@code v1} router (which depends on
 * {@code get_current_user}), not inside the admin subtree; each handler depends on
 * {@code require_permission("quota:read")} (GET) or {@code require_permission("quota:write")} (writes). The guard
 * runs in a {@link ModelAttribute} method, which Spring MVC invokes before handler arguments (bodies, queries) are
 * bound and validated, so authentication/permission errors come before a 422, as in FastAPI. Every read endpoint of
 * this router is a GET and every write endpoint is PUT/POST/PATCH/DELETE, so the HTTP method selects the permission.
 *
 * <p>The workspace quota feature switch ({@code WORKSPACE_QUOTA_ENABLED}) is checked inside the handlers, after
 * request validation, exactly where Python calls {@code _require_workspace_quota_feature()}.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/instances")
public class QuotaRouters {
    /** Error detail when the workspace quota feature is switched off. */
    public static final String WORKSPACE_QUOTA_FEATURE_DISABLED = "WORKSPACE_QUOTA_FEATURE_DISABLED";

    /** Permission required by read endpoints. */
    static final String READ_QUOTA = "quota:read";

    /** Permission required by write endpoints. */
    static final String WRITE_QUOTA = "quota:write";

    /** Request attribute holding the acting user id ({@code _actor(user)}), absent when blank. */
    static final String ACTOR_ATTR = "com.openjiuwen.manager.server.routers.QuotaRouters.actor";

    private final AuthGuards authGuards;

    private final Settings settings;

    private final WorkspaceQuotaPolicyService workspaceQuotaSvc;

    private final WorkspaceQuotaUsageService workspaceQuotaUsageSvc;

    private final TeamQuotaPolicyService teamQuotaSvc;

    private final TeamSwarmflowPolicyService teamSwarmflowSvc;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and permission guards
     * @param settings manager settings
     * @param workspaceQuotaSvc workspace quota policy service
     * @param workspaceQuotaUsageSvc workspace quota usage service
     * @param teamQuotaSvc team quota policy service
     * @param teamSwarmflowSvc team swarmflow policy service
     */
    public QuotaRouters(AuthGuards authGuards, Settings settings, WorkspaceQuotaPolicyService workspaceQuotaSvc,
            WorkspaceQuotaUsageService workspaceQuotaUsageSvc, TeamQuotaPolicyService teamQuotaSvc,
            TeamSwarmflowPolicyService teamSwarmflowSvc) {
        this.authGuards = authGuards;
        this.settings = settings;
        this.workspaceQuotaSvc = workspaceQuotaSvc;
        this.workspaceQuotaUsageSvc = workspaceQuotaUsageSvc;
        this.teamQuotaSvc = teamQuotaSvc;
        this.teamSwarmflowSvc = teamSwarmflowSvc;
    }

    /**
     * v1 router guard ({@code get_current_user}) followed by {@code require_permission(...)} (which depends on
     * {@code require_manager_surface}); stores {@code _actor(user)} for the handlers.
     *
     * @param authorization the {@code Authorization} header, may be absent
     * @param request current request
     */
    @ModelAttribute
    public void requireQuotaPermission(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        var user = authGuards.getCurrentUser(authorization);
        String method = request.getMethod();
        String permission = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)
                ? READ_QUOTA
                : WRITE_QUOTA;
        authGuards.requirePermission(authGuards.requireManagerSurface(user), permission);
        actor(user.userId()).ifPresent(actorId -> request.setAttribute(ACTOR_ATTR, actorId));
    }

    // ------------------------------------------------------------------ workspace quota

    /**
     * {@code GET /api/v1/instances/{cluster_id}/workspace-quota/policies}.
     *
     * @param clusterId cluster id
     * @param query list query
     * @return the paged list
     */
    @GetMapping("/{cluster_id}/workspace-quota/policies")
    public ResponseModel<Object> listWorkspaceQuotaPolicies(
            @PathVariable("cluster_id") String clusterId,
            @Valid @ModelAttribute WorkspaceQuotaPolicyListQuery query) {
        requireWorkspaceQuotaFeature();
        Object data = workspaceQuotaSvc.listPolicies(clusterId, query);
        return ResponseModel.success(data);
    }

    /**
     * {@code POST /api/v1/instances/{cluster_id}/workspace-quota/policies}.
     *
     * @param clusterId cluster id
     * @param body create body
     * @param actorId acting user id
     * @return the created policy
     */
    @PostMapping("/{cluster_id}/workspace-quota/policies")
    public ResponseModel<Object> createWorkspaceQuotaPolicy(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody WorkspaceQuotaPolicyCreateBody body,
            @RequestAttribute(value = ACTOR_ATTR, required = false) String actorId) {
        requireWorkspaceQuotaFeature();
        Object data;
        try {
            data = workspaceQuotaSvc.create(
                    clusterId,
                    body.policyName(),
                    body.policyDesc(),
                    body.matchExpr(),
                    body.priority(),
                    body.limitBytes(),
                    body.softPercent(),
                    body.hardPercent(),
                    body.sourceOrderNum(),
                    actorId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return ResponseModel.success(data);
    }

    /**
     * {@code PATCH /api/v1/instances/{cluster_id}/workspace-quota/policies/{policy_id}}.
     *
     * @param clusterId cluster id
     * @param policyId policy id
     * @param body partial update body
     * @param actorId acting user id
     * @return the updated policy
     */
    @PatchMapping("/{cluster_id}/workspace-quota/policies/{policy_id}")
    public ResponseModel<Object> patchWorkspaceQuotaPolicy(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("policy_id") String policyId,
            @Valid @RequestBody WorkspaceQuotaPolicyPatchBody body,
            @RequestAttribute(value = ACTOR_ATTR, required = false) String actorId) {
        requireWorkspaceQuotaFeature();
        Map<String, Object> changes = body.modelDump(true, false);
        if (changes.isEmpty()) {
            throw httpError(HttpStatus.BAD_REQUEST, "at least one field is required");
        }
        requireNonNullChange(changes, "match_expr");
        requireNonNullChange(changes, "policy_name");
        requireNonNullChange(changes, "soft_percent");
        requireNonNullChange(changes, "hard_percent");
        Optional<Map<String, Object>> data;
        try {
            data = workspaceQuotaSvc.update(policyId, changes, actorId, clusterId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        if (data.isEmpty()) {
            throw httpError(HttpStatus.NOT_FOUND, "workspace quota policy not found");
        }
        return ResponseModel.success(data.get());
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/workspace-quota/policies/{policy_id}}.
     *
     * @param clusterId cluster id
     * @param policyId policy id
     * @return success with null data
     */
    @DeleteMapping("/{cluster_id}/workspace-quota/policies/{policy_id}")
    public ResponseModel<Object> deleteWorkspaceQuotaPolicy(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("policy_id") String policyId) {
        requireWorkspaceQuotaFeature();
        try {
            workspaceQuotaSvc.delete(policyId, clusterId);
        } catch (IllegalArgumentException exc) {
            String message = exc.getMessage() == null ? "" : exc.getMessage();
            HttpStatus status = message.contains("not found") ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            throw httpError(status, exc);
        }
        return ResponseModel.success();
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/workspace-quota/effective}.
     *
     * @param clusterId cluster id
     * @param query user / group / bot ids
     * @return the effective policy
     */
    @GetMapping("/{cluster_id}/workspace-quota/effective")
    public ResponseModel<Object> getWorkspaceQuotaEffective(
            @PathVariable("cluster_id") String clusterId,
            @Valid @ModelAttribute WorkspaceQuotaEffectiveQuery query) {
        requireWorkspaceQuotaFeature();
        Optional<Map<String, Object>> data =
                workspaceQuotaSvc.effective(clusterId, query.userId(), query.groupId(), query.botId());
        if (data.isEmpty()) {
            throw httpError(HttpStatus.NOT_FOUND, "no matching workspace quota policy");
        }
        return ResponseModel.success(data.get());
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/workspace-quota/usage}.
     *
     * @param clusterId cluster id
     * @param query usage list query
     * @param actorId acting user id
     * @return the paged usage list
     */
    @GetMapping("/{cluster_id}/workspace-quota/usage")
    public ResponseModel<Object> listWorkspaceQuotaUsage(
            @PathVariable("cluster_id") String clusterId,
            @Valid @ModelAttribute WorkspaceQuotaUsageListQuery query,
            @RequestAttribute(value = ACTOR_ATTR, required = false) String actorId) {
        requireWorkspaceQuotaFeature();
        Object data;
        try {
            data = workspaceQuotaUsageSvc.listUsage(clusterId, query, actorId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return ResponseModel.success(data);
    }

    // ------------------------------------------------------------------ team quota

    /**
     * {@code GET /api/v1/instances/{cluster_id}/team-quota/policies}.
     *
     * @param clusterId cluster id
     * @return {@code {items, total}}
     */
    @GetMapping("/{cluster_id}/team-quota/policies")
    public ResponseModel<Object> listTeamQuotaPolicies(@PathVariable("cluster_id") String clusterId) {
        return ResponseModel.success(teamQuotaSvc.listPolicies(clusterId));
    }

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/team-quota/policy}.
     *
     * @param clusterId cluster id
     * @param body upsert body
     * @param actorId acting user id
     * @return the stored policy
     */
    @PutMapping("/{cluster_id}/team-quota/policy")
    public ResponseModel<Object> upsertTeamQuotaPolicy(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody TeamQuotaPolicyUpsertBody body,
            @RequestAttribute(value = ACTOR_ATTR, required = false) String actorId) {
        Object data;
        try {
            data = teamQuotaSvc.upsert(
                    clusterId,
                    body.policyId(),
                    body.policyName(),
                    body.policyDesc(),
                    body.matchExpr(),
                    body.priority(),
                    body.maxTeamsPerUser(),
                    body.maxTeammatesPerTeam(),
                    body.maxTeamsPerOrg(),
                    body.enabled(),
                    actorId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return ResponseModel.success(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/team-quota/policies/{policy_id}}.
     *
     * @param clusterId cluster id
     * @param policyId policy id
     * @return {@code {ok: true}}
     */
    @DeleteMapping("/{cluster_id}/team-quota/policies/{policy_id}")
    public ResponseModel<Object> deleteTeamQuotaPolicy(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("policy_id") String policyId) {
        try {
            teamQuotaSvc.delete(policyId, clusterId);
        } catch (IllegalArgumentException exc) {
            HttpStatus status = "policy not found".equals(exc.getMessage())
                    ? HttpStatus.NOT_FOUND
                    : HttpStatus.BAD_REQUEST;
            throw httpError(status, exc);
        }
        return ResponseModel.success(okData());
    }

    /**
     * {@code GET /api/v1/instances/{cluster_id}/team-quota/usage}.
     *
     * @param clusterId cluster id
     * @return the Gateway usage result
     */
    @GetMapping("/{cluster_id}/team-quota/usage")
    public ResponseModel<Object> listTeamQuotaUsage(@PathVariable("cluster_id") String clusterId) {
        Object data;
        try {
            data = teamQuotaSvc.listUsage(clusterId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return ResponseModel.success(data);
    }

    // ------------------------------------------------------------------ team swarmflow

    /**
     * {@code GET /api/v1/instances/{cluster_id}/team-swarmflow/policies}.
     *
     * @param clusterId cluster id
     * @return {@code {items, total}}
     */
    @GetMapping("/{cluster_id}/team-swarmflow/policies")
    public ResponseModel<Object> listTeamSwarmflowPolicies(@PathVariable("cluster_id") String clusterId) {
        return ResponseModel.success(teamSwarmflowSvc.listPolicies(clusterId));
    }

    /**
     * {@code PUT /api/v1/instances/{cluster_id}/team-swarmflow/policy}.
     *
     * @param clusterId cluster id
     * @param body upsert body
     * @param actorId acting user id
     * @return the stored policy
     */
    @PutMapping("/{cluster_id}/team-swarmflow/policy")
    public ResponseModel<Object> upsertTeamSwarmflowPolicy(
            @PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody TeamSwarmflowPolicyUpsertBody body,
            @RequestAttribute(value = ACTOR_ATTR, required = false) String actorId) {
        Object data;
        try {
            data = teamSwarmflowSvc.upsert(
                    clusterId,
                    body.policyId(),
                    body.policyName(),
                    body.policyDesc(),
                    body.matchExpr(),
                    body.priority(),
                    body.swarmflow() != null ? swarmflowDump(body.swarmflow()) : null,
                    body.enabled(),
                    actorId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return ResponseModel.success(data);
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/team-swarmflow/policies/{policy_id}}.
     *
     * @param clusterId cluster id
     * @param policyId policy id
     * @return {@code {ok: true}}
     */
    @DeleteMapping("/{cluster_id}/team-swarmflow/policies/{policy_id}")
    public ResponseModel<Object> deleteTeamSwarmflowPolicy(
            @PathVariable("cluster_id") String clusterId,
            @PathVariable("policy_id") String policyId) {
        try {
            teamSwarmflowSvc.delete(policyId, clusterId);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return ResponseModel.success(okData());
    }

    // ------------------------------------------------------------------ helpers

    /** Python {@code _require_workspace_quota_feature}. */
    private void requireWorkspaceQuotaFeature() {
        if (!settings.workspaceQuotaEnabled()) {
            throw httpError(HttpStatus.FORBIDDEN, WORKSPACE_QUOTA_FEATURE_DISABLED);
        }
    }

    /** Python {@code _actor(user)}: the stripped user id, or empty when blank. */
    static Optional<String> actor(Object userId) {
        String uid = userId == null ? "" : userId.toString().strip();
        return uid.isEmpty() ? Optional.empty() : Optional.of(uid);
    }

    /** Python {@code body.swarmflow.model_dump()}: every field, nulls included, keyed by wire name. */
    static Map<String, Object> swarmflowDump(SwarmflowConfig swarmflow) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allowed", swarmflow.allowed());
        out.put("default_enabled", swarmflow.defaultEnabled());
        out.put("max_workflows", swarmflow.maxWorkflows());
        out.put("agents_per_run", swarmflow.agentsPerRun());
        out.put("max_agents_total", swarmflow.maxAgentsTotal());
        out.put("swarmflow_budget", swarmflow.swarmflowBudget());
        return out;
    }

    private static void requireNonNullChange(Map<String, Object> changes, String field) {
        if (changes.containsKey(field) && changes.get(field) == null) {
            throw httpError(HttpStatus.BAD_REQUEST, field + " cannot be null");
        }
    }

    private static Map<String, Object> okData() {
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("ok", Boolean.TRUE);
        return ok;
    }

    private static ResponseStatusException httpError(HttpStatus status, IllegalArgumentException exc) {
        return new ResponseStatusException(status, exc.getMessage() == null ? "" : exc.getMessage(), exc);
    }

    private static ResponseStatusException httpError(HttpStatus status, String detail) {
        return new ResponseStatusException(status, detail);
    }
}
