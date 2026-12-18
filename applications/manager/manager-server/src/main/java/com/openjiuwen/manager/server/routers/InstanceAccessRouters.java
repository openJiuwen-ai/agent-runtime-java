/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.authz.IdentityReferenceCount;
import com.openjiuwen.manager.server.core.instanceaccess.GatewayBindingService;
import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantService;
import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule;
import com.openjiuwen.manager.server.infrastructure.ClusterId;
import com.openjiuwen.manager.server.schemas.InstanceBindBody;
import com.openjiuwen.manager.server.schemas.InstanceGrantUpdateBody;
import com.openjiuwen.manager.server.schemas.InstanceUnbindBody;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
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
 * Port of manager_server/routers/instance_access_routers.py.
 *
 * <p>Instance admission API: user/organisation to instance grants ({@code instance_grant}, {@code subject_type}
 * user / org, merging the former user_gateway / org_gateway). Directories (users/orgs) stay global; "who may use
 * which instance" lives in {@code instance_grant}. Agent / service resources live in the instance_resource module;
 * user/org directory CRUD is in the identity service (jiuwenclaw_identity).
 *
 * <p>Python has two routers: {@code instance_grant_router} (mounted at {@code /api/v1/instances}) and
 * {@code gateway_lookup_router} (mounted at {@code /api/v1}); both sit in the admin subtree of register.py
 * ({@code get_current_user} + {@code require_admin}). The guard runs as a {@link ModelAttribute} method before the
 * body is bound, and stores the {@code granted_by} value (the admin's user id, or {@code null}) as a request
 * attribute for the write handlers.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class InstanceAccessRouters {
    /** Request attribute holding Python {@code _granted_by(user)}. */
    static final String GRANTED_BY_ATTR = "com.openjiuwen.manager.server.routers.InstanceAccessRouters.granted_by";

    private static final String INSTANCES = "/instances";

    private final AuthGuards authGuards;

    private final DbHandler handler;

    private final ClusterId clusterIds;

    private final IdentityReferenceCount referenceCount;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param handler database handler (Python {@code get_db_handler})
     * @param clusterIds cluster id validation
     * @param referenceCount identity reference counting
     */
    public InstanceAccessRouters(AuthGuards authGuards, DbHandler handler, ClusterId clusterIds,
            IdentityReferenceCount referenceCount) {
        this.authGuards = authGuards;
        this.handler = handler;
        this.clusterIds = clusterIds;
        this.referenceCount = referenceCount;
    }

    /**
     * Admin guard ({@code Depends(require_admin)}); records {@code granted_by} for the handlers.
     *
     * @param authorization {@code Authorization} header
     * @param request current request
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        var user = authGuards.requireAdmin(authGuards.requireManagerSurface(authGuards.getCurrentUser(authorization)));
        String userId = user == null || user.userId() == null ? "" : String.valueOf(user.userId());
        if (!userId.isEmpty()) {
            request.setAttribute(GRANTED_BY_ATTR, userId);
        }
    }

    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    /** Python {@code _jid}: validates that the instance exists and returns the normalised id; unknown ids → 404. */
    private String jid(String clusterId) {
        try {
            return clusterIds.validateClusterId(handler, clusterId);
        } catch (IllegalArgumentException exc) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, String.valueOf(exc.getMessage()), exc);
        }
    }

    private static ResponseStatusException badRequest(IllegalArgumentException exc) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
    }

    private static Map<String, Object> itemsWithIds(List<Map<String, Object>> items, String idsKey) {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> x : items) {
            Object sid = x.get("subject_id");
            String text = sid == null ? "" : String.valueOf(sid);
            ids.add(text);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put(idsKey, ids);
        return data;
    }

    private static InstanceGrantServiceModule.GrantOptions grantOptions(InstanceBindBody body, String grantedBy) {
        return new InstanceGrantServiceModule.GrantOptions(grantedBy, body.loginPolicy(), body.expiresAt(),
                Boolean.TRUE.equals(body.enabled()));
    }

    private static InstanceGrantService.GrantPatch grantPatch(InstanceGrantUpdateBody body, String grantedBy) {
        return new InstanceGrantService.GrantPatch(body.enabled(), body.loginPolicy(), body.expiresAt(),
                Boolean.TRUE.equals(body.clearExpiresAt()), grantedBy);
    }

    private Object bind(GatewayBindingService svc, String clusterId, InstanceBindBody body, String grantedBy) {
        String jid = jid(clusterId);
        try {
            return svc.bind(jid, body.ids(), grantOptions(body, grantedBy));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
    }

    private Object update(GatewayBindingService svc, String clusterId, String subjectId,
            InstanceGrantUpdateBody body, String grantedBy) {
        String jid = jid(clusterId);
        Optional<Map<String, Object>> row;
        try {
            row = svc.updateGrant(jid, subjectId, grantPatch(body, grantedBy));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return row.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "instance grant not found"));
    }

    // ---------- users <-> instance ----------

    /**
     * {@code GET /api/v1/instances/{cluster_id}/users}.
     *
     * @param clusterId instance id
     * @return grants and user ids
     */
    @GetMapping(INSTANCES + "/{cluster_id}/users")
    public ResponseModel<Object> listInstanceUserGrants(@PathVariable("cluster_id") String clusterId) {
        String jid = jid(clusterId);
        List<Map<String, Object>> items = InstanceGrantServiceModule.userGatewayService(handler).listGrants(jid);
        return ok(itemsWithIds(items, "user_ids"));
    }

    /**
     * {@code POST /api/v1/instances/{cluster_id}/users}.
     *
     * @param clusterId instance id
     * @param body ids and grant attributes
     * @param grantedBy admin user id
     * @return added / skipped ids
     */
    @PostMapping(INSTANCES + "/{cluster_id}/users")
    public ResponseModel<Object> grantInstanceUsers(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody InstanceBindBody body,
            @RequestAttribute(value = GRANTED_BY_ATTR, required = false) String grantedBy) {
        return ok(bind(InstanceGrantServiceModule.userGatewayService(handler), clusterId, body, grantedBy));
    }

    /**
     * {@code PATCH /api/v1/instances/{cluster_id}/users/{user_id}}.
     *
     * @param clusterId instance id
     * @param userId user id
     * @param body changes
     * @param grantedBy admin user id
     * @return the updated grant
     */
    @PatchMapping(INSTANCES + "/{cluster_id}/users/{user_id}")
    public ResponseModel<Object> updateInstanceUserGrant(@PathVariable("cluster_id") String clusterId,
            @PathVariable("user_id") String userId, @Valid @RequestBody InstanceGrantUpdateBody body,
            @RequestAttribute(value = GRANTED_BY_ATTR, required = false) String grantedBy) {
        return ok(update(InstanceGrantServiceModule.userGatewayService(handler), clusterId, userId, body,
                grantedBy));
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/users}.
     *
     * @param clusterId instance id
     * @param body ids to revoke
     * @return removed ids
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/users")
    public ResponseModel<Object> revokeInstanceUserGrants(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody InstanceUnbindBody body) {
        String jid = jid(clusterId);
        return ok(InstanceGrantServiceModule.userGatewayService(handler).unbind(jid, body.ids()));
    }

    // ---------- organisations <-> instance ----------

    /**
     * {@code GET /api/v1/instances/{cluster_id}/orgs}.
     *
     * @param clusterId instance id
     * @return grants and group ids
     */
    @GetMapping(INSTANCES + "/{cluster_id}/orgs")
    public ResponseModel<Object> listInstanceOrgGrants(@PathVariable("cluster_id") String clusterId) {
        String jid = jid(clusterId);
        List<Map<String, Object>> items = InstanceGrantServiceModule.orgGatewayService(handler).listGrants(jid);
        return ok(itemsWithIds(items, "group_ids"));
    }

    /**
     * {@code POST /api/v1/instances/{cluster_id}/orgs}.
     *
     * @param clusterId instance id
     * @param body ids and grant attributes
     * @param grantedBy admin user id
     * @return added / skipped ids
     */
    @PostMapping(INSTANCES + "/{cluster_id}/orgs")
    public ResponseModel<Object> grantInstanceOrgs(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody InstanceBindBody body,
            @RequestAttribute(value = GRANTED_BY_ATTR, required = false) String grantedBy) {
        return ok(bind(InstanceGrantServiceModule.orgGatewayService(handler), clusterId, body, grantedBy));
    }

    /**
     * {@code PATCH /api/v1/instances/{cluster_id}/orgs/{group_id}}.
     *
     * @param clusterId instance id
     * @param groupId group id
     * @param body changes
     * @param grantedBy admin user id
     * @return the updated grant
     */
    @PatchMapping(INSTANCES + "/{cluster_id}/orgs/{group_id}")
    public ResponseModel<Object> updateInstanceOrgGrant(@PathVariable("cluster_id") String clusterId,
            @PathVariable("group_id") String groupId, @Valid @RequestBody InstanceGrantUpdateBody body,
            @RequestAttribute(value = GRANTED_BY_ATTR, required = false) String grantedBy) {
        return ok(update(InstanceGrantServiceModule.orgGatewayService(handler), clusterId, groupId, body,
                grantedBy));
    }

    /**
     * {@code DELETE /api/v1/instances/{cluster_id}/orgs}.
     *
     * @param clusterId instance id
     * @param body ids to revoke
     * @return removed ids
     */
    @DeleteMapping(INSTANCES + "/{cluster_id}/orgs")
    public ResponseModel<Object> revokeInstanceOrgGrants(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody InstanceUnbindBody body) {
        String jid = jid(clusterId);
        return ok(InstanceGrantServiceModule.orgGatewayService(handler).unbind(jid, body.ids()));
    }

    // ---------- reverse lookup (mounted at /v1 root, no /instances prefix) ----------

    /**
     * {@code GET /api/v1/user-gateways?user_ids=a,b}: which instances each user is granted.
     *
     * @param userIds comma-separated user ids
     * @return {@code {"bindings": {...}}}
     */
    @GetMapping("/user-gateways")
    public ResponseModel<Object> listUserInstanceGrants(
            @RequestParam(value = "user_ids", defaultValue = "") String userIds) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("bindings", InstanceGrantServiceModule.userGatewayService(handler).listInstancesFor(
                splitIds(userIds)));
        return ok(data);
    }

    /**
     * {@code GET /api/v1/org-gateways?group_ids=a,b}: which instances each organisation is granted.
     *
     * @param groupIds comma-separated group ids
     * @return {@code {"bindings": {...}}}
     */
    @GetMapping("/org-gateways")
    public ResponseModel<Object> listOrgInstanceGrants(
            @RequestParam(value = "group_ids", defaultValue = "") String groupIds) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("bindings", InstanceGrantServiceModule.orgGatewayService(handler).listInstancesFor(
                splitIds(groupIds)));
        return ok(data);
    }

    /**
     * {@code GET /api/v1/org-references/{group_id}}: before deleting/disabling an organisation, counts manager-side
     * admission grants, agent authorisation scopes and quota policies that reference it.
     *
     * @param groupId group id
     * @return the reference counts
     */
    @GetMapping("/org-references/{group_id}")
    public ResponseModel<Object> getOrgReferences(@PathVariable("group_id") String groupId) {
        try {
            return ok(referenceCount.countOrgReferences(handler, groupId));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
    }

    /**
     * {@code GET /api/v1/user-references/{user_id}}: before deleting/disabling a user, counts manager-side
     * admission grants, agent authorisation scopes and quota policies that reference it.
     *
     * @param userId user id
     * @return the reference counts
     */
    @GetMapping("/user-references/{user_id}")
    public ResponseModel<Object> getUserReferences(@PathVariable("user_id") String userId) {
        try {
            return ok(referenceCount.countUserReferences(handler, userId));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
    }

    /** Python {@code [x for x in ids.split(",") if x.strip()]} (items are not stripped here). */
    private static List<String> splitIds(String raw) {
        List<String> ids = new ArrayList<>();
        for (String x : raw.split(",", -1)) {
            if (!x.strip().isEmpty()) {
                ids.add(x);
            }
        }
        return ids;
    }
}
