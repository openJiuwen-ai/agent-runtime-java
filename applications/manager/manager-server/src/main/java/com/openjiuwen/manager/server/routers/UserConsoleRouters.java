/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.core.approval.PendingWorkspaceExpandExistsError;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadError;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadService;
import com.openjiuwen.manager.server.core.userconsole.UserConsoleService;
import com.openjiuwen.manager.server.core.userconsole.UserFaceUpstream;
import com.openjiuwen.manager.server.core.userconsole.UserFaceUpstreams;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.SkillUploadInstallResultBody;
import com.openjiuwen.manager.server.schemas.SkillUploadSubmitBody;
import com.openjiuwen.manager.server.schemas.UserConsoleExpandSubmitBody;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of manager_server/routers/user_console_routers.py.
 *
 * <p>User console API (agent contexts the current user may access, user-plane routing, expansion requests):
 * <ul>
 *   <li>{@code GET /v1/user-console/agent-contexts}</li>
 *   <li>{@code POST /v1/user-console/active-cluster} (writes Cookie {@code cluster_id})</li>
 *   <li>{@code DELETE /v1/user-console/active-cluster} (clears Cookie {@code cluster_id}; see
 *       {@link PublicUserConsoleRouters})</li>
 *   <li>{@code GET /v1/user-console/user-face-upstream} (nginx {@code auth_request} upstream resolution)</li>
 *   <li>{@code POST /v1/user-console/workspace/expand-requests}</li>
 *   <li>{@code GET /v1/user-console/approvals/candidates}</li>
 *   <li>{@code GET /v1/user-console/approvals/mine}</li>
 *   <li>{@code POST /v1/user-console/approvals/{order_num}/cancel}</li>
 *   <li>skill upload requests under {@code /v1/user-console/skills/upload-requests}</li>
 * </ul>
 * Identity comes from the JWT ({@code get_current_user}); organization ids are {@code claims.groups}.
 *
 * <p>register.py mounts {@code user_console_router} at {@code /api/v1/user-console} behind
 * {@code get_current_user} + {@code require_user_surface}. The guard runs in a {@link ModelAttribute} method, which
 * Spring MVC invokes before request bodies are bound and validated, so 401/403 win over 422 as in FastAPI.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/user-console")
public class UserConsoleRouters {
    /** Error detail when the workspace quota feature is disabled. */
    public static final String WORKSPACE_QUOTA_FEATURE_DISABLED = "WORKSPACE_QUOTA_FEATURE_DISABLED";

    /** Request attribute holding the current user id resolved by the guard. */
    static final String USER_ID_ATTR = "com.openjiuwen.manager.server.routers.UserConsoleRouters.userId";

    /** Request attribute holding the current user's JWT groups resolved by the guard. */
    static final String GROUPS_ATTR = "com.openjiuwen.manager.server.routers.UserConsoleRouters.groups";

    private static final Logger LOG = LoggerFactory.getLogger(UserConsoleRouters.class);

    /**
     * TTL of the per-uid platform_admin cache (issue #124 review #3): resolve_user_face_upstream is an nginx
     * auth_request sub-request hit by every user-plane resource request; AuthzService.is_platform_admin does at
     * least one list_records plus N gets without a cache, so querying the DB directly would scale DB load linearly
     * with QPS. platform_admin changes rarely (role bindings are admin operations), so 5 s covers most of the hot
     * path.
     */
    private static final long PLATFORM_ADMIN_CACHE_TTL_NANOS = 5_000_000_000L;

    private static final long ACTIVE_CLUSTER_COOKIE_MAX_AGE_S = 60L * 60 * 24 * 30;

    private final Map<String, AdminCacheEntry> platformAdminCache = new ConcurrentHashMap<>();

    private final AuthGuards authGuards;

    private final UserConsoleService userConsoleService;

    private final UserFaceUpstream userFaceUpstream;

    private final ApprovalService approvalService;

    private final SkillUploadService skillUploadService;

    private final AuthzService authzService;

    private final Settings settings;

    private record AdminCacheEntry(long expiresAtNanos, boolean value) {
    }

    /**
     * Creates the controller.
     *
     * @param authGuards authentication guards
     * @param userConsoleService user console service
     * @param userFaceUpstream user-plane upstream resolver
     * @param approvalService approval service
     * @param skillUploadService skill upload service
     * @param authzService authorization service ({@code is_platform_admin})
     * @param settings manager settings
     */
    public UserConsoleRouters(AuthGuards authGuards, UserConsoleService userConsoleService,
            UserFaceUpstream userFaceUpstream, ApprovalService approvalService, SkillUploadService skillUploadService,
            AuthzService authzService, Settings settings) {
        this.authGuards = authGuards;
        this.userConsoleService = userConsoleService;
        this.userFaceUpstream = userFaceUpstream;
        this.approvalService = approvalService;
        this.skillUploadService = skillUploadService;
        this.authzService = authzService;
        this.settings = settings;
    }

    /**
     * Guard of the subtree ({@code Depends(get_current_user)} + {@code Depends(require_user_surface)} in
     * register.py); exposes the user id and JWT groups to the handlers.
     *
     * @param authorization {@code Authorization} header
     * @param request current request
     */
    @ModelAttribute
    public void requireUserSurface(@RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        var user = authGuards.requireUserSurface(authGuards.getCurrentUser(authorization));
        String userId = user == null || user.userId() == null ? "" : String.valueOf(user.userId());
        List<String> groups = new ArrayList<>();
        if (user != null && user.groups() != null) {
            for (Object group : user.groups()) {
                // Keep null entries as null: the service maps them like Python str(None) instead of "null".
                groups.add(group == null ? null : String.valueOf(group));
            }
        }
        request.setAttribute(USER_ID_ATTR, userId);
        request.setAttribute(GROUPS_ATTR, groups);
    }

    /**
     * Cached {@code is_platform_admin} check.
     *
     * <p>A DB error degrades to {@code false} (router answers 403) so auth_request never returns 5xx and drags the
     * whole user plane to 500 (issue #124 review #1).
     */
    private boolean isPlatformAdminCached(String uid) {
        if (uid.isEmpty()) {
            return false;
        }
        long now = System.nanoTime();
        AdminCacheEntry hit = platformAdminCache.get(uid);
        if (hit != null) {
            if (hit.expiresAtNanos() - now > 0) {
                return hit.value();
            }
            platformAdminCache.remove(uid, hit);
        }
        boolean value;
        try {
            value = authzService.isPlatformAdmin(uid);
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception` (DB hiccup, pool exhaustion, ...): degrade without caching so the
            // next request retries; never let auth_request surface a 5xx.
            LOG.debug("is_platform_admin failed for uid={}: {}", uid, exc.toString());
            return false;
        }
        platformAdminCache.put(uid, new AdminCacheEntry(now + PLATFORM_ADMIN_CACHE_TTL_NANOS, value));
        return value;
    }

    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    /** Unwraps an {@link Optional} service result to the Python {@code None}-or-value shape. */
    private static Object unwrap(Object result) {
        if (result instanceof Optional<?> optional) {
            return optional.orElse(null);
        }
        return result;
    }

    /**
     * Returns the accessible combinations from {@code instance_grant} + {@code instance_agent_resource}.
     *
     * <p>Business keys: {@code bot_id} / {@code group_id} / {@code user_id} (all ids). Returns
     * {@code agent_name}, {@code agent_id} / {@code runtime_template_id} / {@code agent_template_id},
     * {@code resource_name}, {@code group_name} / {@code cluster_name}; an empty list carries
     * {@code empty_reason}: {@code no_grant} (no grant / no match) or {@code no_agent_template} (no valid agent
     * resource).
     *
     * @param userId current user id
     * @param groups current user's JWT groups
     * @param authorization {@code Authorization} header
     * @return {@code {"contexts", "empty_reason"}}
     */
    @GetMapping("/agent-contexts")
    public ResponseModel<Object> listMyAgentContexts(@RequestAttribute(USER_ID_ATTR) String userId,
            @RequestAttribute(GROUPS_ATTR) List<String> groups,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        Map<String, Object> data = userConsoleService.listAccessibleContextsWithMeta(userId, groups, authorization);
        return ok(data);
    }

    /**
     * Sets the user-plane dynamic reverse proxy Cookie ({@code cluster_id}).
     *
     * @param body selected cluster
     * @param response servlet response
     * @param userId current user id
     * @param groups current user's JWT groups
     * @return {@code {"cluster_id"}}
     */
    @PostMapping("/active-cluster")
    public ResponseModel<Object> setActiveCluster(@Valid @RequestBody ActiveClusterBody body,
            HttpServletResponse response, @RequestAttribute(USER_ID_ATTR) String userId,
            @RequestAttribute(GROUPS_ATTR) List<String> groups) {
        String jid = body.clusterId().strip();
        boolean allowed = userConsoleService.userCanAccessInstance(userId, jid, groups);
        if (!allowed) {
            throw new HttpException(403, "instance not admitted");
        }
        ResponseCookie cookie = ResponseCookie.from(UserFaceUpstream.CLUSTER_ID_COOKIE, jid)
                .path("/")
                .httpOnly(true)
                .sameSite("lax")
                .maxAge(Duration.ofSeconds(ACTIVE_CLUSTER_COOKIE_MAX_AGE_S))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cluster_id", jid);
        return ok(data);
    }

    /**
     * Authenticates and hands out the user-plane upstream origins selected by the Cookie (for nginx
     * {@code auth_request_set}).
     *
     * <p>Response headers: {@code X-Gateway-Http-Upstream} / {@code X-Gateway-Ws-Upstream}. {@code platform_admin}
     * skips the {@code instance_grant} admission check: platform admins need to read gateway-api resources (team
     * quota policies etc.) across all instances. The admin check is cached per uid with a short TTL; DB errors
     * degrade to {@code bypass_admission=False} (403) instead of a 5xx.
     *
     * @param userId current user id
     * @param groups current user's JWT groups
     * @param clusterId Cookie {@code cluster_id}
     * @return empty 200 response with the upstream headers
     */
    @GetMapping("/user-face-upstream")
    public ResponseEntity<Void> resolveUserFaceUpstream(@RequestAttribute(USER_ID_ATTR) String userId,
            @RequestAttribute(GROUPS_ATTR) List<String> groups,
            @CookieValue(name = UserFaceUpstream.CLUSTER_ID_COOKIE, required = false) String clusterId) {
        String uid = userId == null ? "" : userId;
        boolean bypassAdmission = isPlatformAdminCached(uid);
        UserFaceUpstreams upstreams;
        try {
            upstreams = userFaceUpstream.resolveUserFaceUpstreams(uid, groups, clusterId, bypassAdmission);
        } catch (SecurityException exc) {
            throw new HttpException(403, exc.getMessage());
        } catch (NoSuchElementException exc) {
            // auth_request turns anything but 401/403 into 500; missing instance / incomplete upstream are 403.
            throw new HttpException(403, exc.getMessage());
        }
        HttpHeaders headers = new HttpHeaders();
        upstreams.asHeaders().forEach(headers::set);
        headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        return ResponseEntity.ok().headers(headers).build();
    }

    /**
     * User-plane expansion request: checks context admission, resolves the effective quota server-side and
     * creates the order.
     *
     * @param body request body
     * @param userId current user id
     * @param groups current user's JWT groups
     * @param authorization {@code Authorization} header
     * @return {@code {"order_num", "status"}}
     */
    @PostMapping("/workspace/expand-requests")
    public ResponseModel<Object> submitWorkspaceExpand(@Valid @RequestBody UserConsoleExpandSubmitBody body,
            @RequestAttribute(USER_ID_ATTR) String userId, @RequestAttribute(GROUPS_ATTR) List<String> groups,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!settings.workspaceQuotaEnabled()) {
            throw new HttpException(403, WORKSPACE_QUOTA_FEATURE_DISABLED);
        }
        boolean allowed = userConsoleService.userCanAccessContext(userId, body.clusterId(), body.groupId(),
                body.botId(), groups, authorization);
        if (!allowed) {
            throw new HttpException(403, "context not admitted");
        }
        Object result;
        try {
            result = approvalService.submitFromUserConsole(userId, body.groupId(), body.botId(), body.clusterId(),
                    body.requestedLimitBytes(), body.reason(), body.usedBytes(), body.approverId());
        } catch (PendingWorkspaceExpandExistsError exc) {
            // 409: conflict carrying the existing order number, so the client can jump to it instead of seeing a
            // vague failure after a timeout retry.
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("code", exc.getCode());
            detail.put("message", exc.getMessage());
            detail.put("order_num", exc.getOrderNum());
            throw new HttpException(409, detail);
        } catch (IllegalArgumentException exc) {
            throw new HttpException(400, exc.getMessage());
        }
        return ok(result);
    }

    /**
     * Approver candidates for an expansion request: holders of {@code approval:act} other than the current user.
     *
     * @param userId current user id
     * @return {@code {"items": [...]}}
     */
    @GetMapping("/approvals/candidates")
    public ResponseModel<Object> listApprovalCandidates(@RequestAttribute(USER_ID_ATTR) String userId) {
        Object items = approvalService.listApproverCandidates(userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        return ok(data);
    }

    /**
     * Applicant-side "my requests": generic approval list filtered by business type / status / keyword.
     * {@code search} matches the order number, title and reason.
     *
     * @param userId current user id
     * @param businessType business type filter (max 64 chars)
     * @param status status filter
     * @param search keyword (max 128 chars)
     * @return {@code {"items": [...]}}
     */
    @GetMapping("/approvals/mine")
    public ResponseModel<Object> listMyApprovals(@RequestAttribute(USER_ID_ATTR) String userId,
            @RequestParam(value = "business_type", required = false) @Size(max = 64) String businessType,
            @RequestParam(value = "status", required = false)
            @Pattern(regexp = "pending|approved|rejected|cancelled|expired") String status,
            @RequestParam(value = "search", required = false) @Size(max = 128) String search) {
        Object items;
        try {
            items = approvalService.listMine(userId, businessType, status, search);
        } catch (IllegalArgumentException exc) {
            throw new HttpException(400, exc.getMessage());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        return ok(data);
    }

    /**
     * Enterprise per-package upload: validates and creates the order; the same order number is idempotent, and a
     * request with the same name or package reuses the in-flight order.
     *
     * @param body request body
     * @param userId current user id
     * @param groups current user's JWT groups
     * @param authorization {@code Authorization} header
     * @return submit result
     */
    @PostMapping("/skills/upload-requests")
    public ResponseModel<Object> submitSkillUploadRequest(@Valid @RequestBody SkillUploadSubmitBody body,
            @RequestAttribute(USER_ID_ATTR) String userId, @RequestAttribute(GROUPS_ATTR) List<String> groups,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        boolean allowed = userConsoleService.userCanAccessContext(userId, body.clusterId(), body.groupId(),
                body.botId(), groups, authorization);
        if (!allowed) {
            throw new HttpException(403, "context not admitted");
        }
        Object result;
        try {
            result = skillUploadService.submit(new SkillUploadService.SubmitRequest(userId,
                    body.clusterId(), body.groupId(), body.botId(), body.reason(), body.approverId(),
                    Boolean.TRUE.equals(body.replace()), body.packageInfo()));
        } catch (SkillUploadError exc) {
            throw new HttpException(exc.statusCode(), exc.message());
        }
        return ok(unwrap(result));
    }

    /**
     * Applicant-side "my uploads": in progress / history / all.
     *
     * @param userId current user id
     * @param clusterId cluster filter (max 64 chars)
     * @param scope {@code active}, {@code history} or {@code all}
     * @param status status filter
     * @param page page number (&gt;= 1)
     * @param pageSize page size (1..50)
     * @return paged result
     */
    @GetMapping("/skills/upload-requests")
    public ResponseModel<Object> listSkillUploadRequests(@RequestAttribute(USER_ID_ATTR) String userId,
            @RequestParam(value = "cluster_id", required = false) @Size(max = 64) String clusterId,
            @RequestParam(value = "scope", required = false) @Pattern(regexp = "active|history|all") String scope,
            @RequestParam(value = "status", required = false)
            @Pattern(regexp = "pending|approved|rejected|expired") String status,
            @RequestParam(value = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(value = "page_size", defaultValue = "10") @Min(1) @Max(50) int pageSize) {
        Object result;
        try {
            // No @RequestParam defaultValue for the Literal params: Spring would also apply it to "?scope=", which
            // FastAPI rejects with 422 (the empty string fails the @Pattern instead).
            result = skillUploadService.listMine(userId, clusterId, scope == null ? "all" : scope, status, page,
                    pageSize);
        } catch (SkillUploadError exc) {
            throw new HttpException(exc.statusCode(), exc.message());
        }
        return ok(unwrap(result));
    }

    /**
     * Pre-check after staging an upload: when an in-flight order exists for the same skill name or package it is
     * returned directly and the frontend skips the approver selection step.
     *
     * @param userId current user id
     * @param clusterId cluster id (required, max 64 chars)
     * @param skillName skill name (max 128 chars)
     * @param digest package digest (max 71 chars)
     * @return the active order or null
     */
    @GetMapping("/skills/upload-requests/active")
    public ResponseModel<Object> findActiveSkillUploadRequest(@RequestAttribute(USER_ID_ATTR) String userId,
            @RequestParam("cluster_id") @Size(max = 64) String clusterId,
            @RequestParam(value = "skill_name", defaultValue = "") @Size(max = 128) String skillName,
            @RequestParam(value = "digest", defaultValue = "") @Size(max = 71) String digest) {
        Object result;
        try {
            result = skillUploadService.findActive(userId, clusterId, skillName, digest);
        } catch (SkillUploadError exc) {
            throw new HttpException(exc.statusCode(), exc.message());
        }
        return ok(unwrap(result));
    }

    /**
     * Order detail; {@code view=authorization} only returns the summary the Gateway uses to re-check.
     *
     * @param orderNum order number
     * @param userId current user id
     * @param view {@code full} or {@code authorization}
     * @param clusterId cluster id (max 64 chars)
     * @return order view
     */
    @GetMapping("/skills/upload-requests/{order_num}")
    public ResponseModel<Object> getSkillUploadRequest(@PathVariable("order_num") String orderNum,
            @RequestAttribute(USER_ID_ATTR) String userId,
            @RequestParam(value = "view", required = false) @Pattern(regexp = "full|authorization") String view,
            @RequestParam(value = "cluster_id", required = false) @Size(max = 64) String clusterId) {
        Object result;
        try {
            // Absent view means "full"; "?view=" fails the @Pattern with 422 like the FastAPI Literal.
            result = skillUploadService.getOrder(orderNum, userId, view == null ? "full" : view, clusterId);
        } catch (SkillUploadError exc) {
            throw new HttpException(exc.statusCode(), exc.message());
        }
        return ok(unwrap(result));
    }

    /**
     * Gateway writes back the install result; idempotent and does not change the approval status.
     *
     * @param orderNum order number
     * @param body install result
     * @param userId current user id
     * @return result
     */
    @PostMapping("/skills/upload-requests/{order_num}/install-result")
    public ResponseModel<Object> recordSkillUploadInstallResult(@PathVariable("order_num") String orderNum,
            @Valid @RequestBody SkillUploadInstallResultBody body, @RequestAttribute(USER_ID_ATTR) String userId) {
        Object result;
        try {
            result = skillUploadService.recordInstallResult(new SkillUploadService.InstallResult(orderNum,
                    userId, body.clusterId(), body.uploadId(), body.digest(), body.status(), body.detail()));
        } catch (SkillUploadError exc) {
            throw new HttpException(exc.statusCode(), exc.message());
        }
        return ok(unwrap(result));
    }

    /**
     * The applicant withdraws their own pending request (any business_type).
     *
     * @param orderNum order number
     * @param userId current user id
     * @return {@code {"order_num", "status": "cancelled"}}
     */
    @PostMapping("/approvals/{order_num}/cancel")
    public ResponseModel<Object> cancelMyApproval(@PathVariable("order_num") String orderNum,
            @RequestAttribute(USER_ID_ATTR) String userId) {
        Optional<Map<String, Object>> result;
        try {
            result = approvalService.cancel(orderNum, userId);
        } catch (SecurityException exc) {
            throw new HttpException(403, exc.getMessage());
        } catch (IllegalArgumentException exc) {
            throw new HttpException(400, exc.getMessage());
        }
        if (result.isEmpty()) {
            throw new HttpException(404, "approval order not found");
        }
        return ok(result.get());
    }
}
