/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.schemas.PermissionListQuery;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.RoleCreateBody;
import com.openjiuwen.manager.server.schemas.RoleListQuery;
import com.openjiuwen.manager.server.schemas.RoleUpdateBody;
import com.openjiuwen.manager.server.schemas.RoleUserAssignBody;
import com.openjiuwen.manager.server.schemas.RoleUserListQuery;
import com.openjiuwen.manager.server.schemas.RoleUsersBody;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/routers/authz_routers.py.
 *
 * <p>Manager product roles, permissions and the current user's authorisation. Python mounts {@code authz_router}
 * ({@code prefix="/authz"}) directly under the {@code /v1} router (login required, sibling of the admin subtree)
 * below {@code /api}. {@code GET /authz/me} only needs a logged-in user of any surface; every other read needs
 * {@code require_permission("iam:role:read")} and every write {@code require_permission("iam:role:write")}
 * (manager surface + local permission). The guards run in a {@link ModelAttribute} method, which Spring MVC invokes
 * before request parameters and bodies are bound and validated, so 401/403 win over 422 as in FastAPI. Query
 * constraints use Spring MVC's built-in method validation (no class-level {@code @Validated}, which would switch
 * to an AOP proxy and report every location as {@code body}), giving FastAPI-style {@code ["query", name]} locs.
 *
 * <p>{@code HTTPException(status, detail)} is raised as {@link ResponseStatusException}; the app-wide exception
 * advice renders it as {@code {"detail": ...}}.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/authz")
public class AuthzRouters {
    /** Request attribute holding the guarded current user. */
    static final String USER_ATTR = "com.openjiuwen.manager.server.routers.AuthzRouters.user";

    /** Permission required by the read endpoints. */
    static final String READ_ROLE = "iam:role:read";

    /** Permission required by the write endpoints. */
    static final String WRITE_ROLE = "iam:role:write";

    private static final String ME_PATH = "/api/v1/authz/me";

    private static final String ROLE_NOT_FOUND = "role not found";

    private final AuthGuards authGuards;

    private final AuthzService authzService;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication guards
     * @param authzService authorisation service (Python {@code AuthzService(get_db_handler())})
     */
    public AuthzRouters(AuthGuards authGuards, AuthzService authzService) {
        this.authGuards = authGuards;
        this.authzService = authzService;
    }

    /**
     * Route guards: {@code get_current_user} for {@code GET /authz/me}; otherwise {@code require_permission}
     * (which depends on {@code require_manager_surface}) with {@code iam:role:read} for reads and
     * {@code iam:role:write} for writes.
     *
     * @param authorization {@code Authorization} header
     * @param request current request
     */
    @ModelAttribute
    public void guard(@RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        CurrentUser user = authGuards.getCurrentUser(authorization);
        boolean isRead = "GET".equalsIgnoreCase(request.getMethod());
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (isRead && ME_PATH.equals(pattern)) {
            request.setAttribute(USER_ATTR, user);
            return;
        }
        CurrentUser managerUser = authGuards.requirePermission(authGuards.requireManagerSurface(user),
                isRead ? READ_ROLE : WRITE_ROLE);
        request.setAttribute(USER_ATTR, managerUser);
    }

    private static ResponseModel<Object> ok(Object data) {
        return ResponseModel.success(data);
    }

    /** Python {@code _operator_id}: {@code str(getattr(user, "user_id", "") or "")}. */
    private static String operatorId(CurrentUser user) {
        return user == null || user.userId() == null ? "" : user.userId();
    }

    private static ResponseStatusException roleNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, ROLE_NOT_FOUND);
    }

    private static ResponseStatusException badRequest(IllegalArgumentException exc) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
    }

    /**
     * Returns the authorisation the management UI needs for routes and buttons (role assignments only;
     * {@code is_admin} is not read).
     *
     * @param user current user
     * @return {@code {user_id, role_ids, permissions, manager_access, is_platform_admin}}
     */
    @GetMapping("/me")
    public ResponseModel<Object> getMyAuthorization(@RequestAttribute(USER_ATTR) CurrentUser user) {
        String userId = operatorId(user);
        List<String> permissions = new ArrayList<>(authzService.permissionsForUser(userId));
        permissions.sort(AuthzRouters::compareCodePoints);
        List<String> roleIds = authzService.roleIdsForUser(userId);
        boolean isPlatformAdmin = authzService.isPlatformAdmin(userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user_id", userId);
        data.put("role_ids", roleIds);
        data.put("permissions", permissions);
        data.put("manager_access", authzService.hasManagerAccess(userId));
        data.put("is_platform_admin", isPlatformAdmin);
        return ok(data);
    }

    /**
     * Lists permissions.
     *
     * @param enabled optional enabled filter
     * @param scope optional scope filter: admin, user
     * @param search optional keyword over permission id, name, description (max 256 characters)
     * @return {@code {items}}
     */
    @GetMapping("/permissions")
    public ResponseModel<Object> listPermissions(
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "scope", required = false) @Pattern(regexp = "admin|user") String scope,
            @RequestParam(value = "search", required = false) @Size(max = 256) String search) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", authzService.listPermissions(new PermissionListQuery(enabled, scope, search)));
        return ok(data);
    }

    /**
     * Lists roles.
     *
     * @param page page number (&gt;= 1)
     * @param pageSize page size (1..200)
     * @param enabled optional enabled filter
     * @param scope optional scope filter: admin, user
     * @param search optional keyword over role id, name, description (max 256 characters)
     * @param sortBy sort field: name, description, updated_at, role_id
     * @param sortOrder sort direction: asc, desc
     * @return {@code {items, total, page, page_size}}
     */
    @GetMapping("/roles")
    public ResponseModel<Object> listRoles(
            @RequestParam(value = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(value = "page_size", defaultValue = "20") @Min(1) @Max(200) int pageSize,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "scope", required = false) @Pattern(regexp = "admin|user") String scope,
            @RequestParam(value = "search", required = false) @Size(max = 256) String search,
            @RequestParam(value = "sort_by", required = false) String sortBy,
            @RequestParam(value = "sort_order", required = false) String sortOrder) {
        RoleListQuery query = new RoleListQuery(page, pageSize, enabled, scope, search, sortBy, sortOrder);
        return ok(authzService.listRoles(query));
    }

    /**
     * Reads one role.
     *
     * @param roleId role id
     * @return the role view
     */
    @GetMapping("/roles/{role_id}")
    public ResponseModel<Object> getRole(@PathVariable("role_id") String roleId) {
        return ok(authzService.getRole(roleId).orElseThrow(AuthzRouters::roleNotFound));
    }

    /**
     * Creates a custom role.
     *
     * @param body request body
     * @param user current user
     * @return the created role view
     */
    @PostMapping("/roles")
    public ResponseModel<Object> createRole(@Valid @RequestBody RoleCreateBody body,
            @RequestAttribute(USER_ATTR) CurrentUser user) {
        try {
            return ok(authzService.createRole(new AuthzService.RoleCreateParams(body.roleId(), body.name(),
                    body.description(), body.scope(), body.permissionIds(), operatorId(user))));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
    }

    /**
     * Updates a role.
     *
     * @param roleId role id
     * @param body request body
     * @param user current user
     * @return the updated role view
     */
    @PatchMapping("/roles/{role_id}")
    public ResponseModel<Object> updateRole(@PathVariable("role_id") String roleId,
            @Valid @RequestBody RoleUpdateBody body, @RequestAttribute(USER_ATTR) CurrentUser user) {
        Optional<Map<String, Object>> role;
        try {
            role = authzService.updateRole(roleId, new AuthzService.RoleUpdateParams(body.name(),
                    body.description(), body.scope(), body.enabled(), body.permissionIds(), operatorId(user)));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(role.orElseThrow(AuthzRouters::roleNotFound));
    }

    /**
     * Deletes a custom role.
     *
     * @param roleId role id
     * @param user current user
     * @return {@code {role_id, deleted: true}}
     */
    @DeleteMapping("/roles/{role_id}")
    public ResponseModel<Object> deleteRole(@PathVariable("role_id") String roleId,
            @RequestAttribute(USER_ATTR) CurrentUser user) {
        boolean deleted;
        try {
            deleted = authzService.deleteRole(roleId, operatorId(user));
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        if (!deleted) {
            throw roleNotFound();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("role_id", roleId);
        data.put("deleted", Boolean.TRUE);
        return ok(data);
    }

    /**
     * Lists the users assigned to a role.
     *
     * @param roleId role id
     * @param page page number (&gt;= 1)
     * @param pageSize page size (1..200)
     * @param search optional keyword over user id, granting user (max 256 characters)
     * @param sortBy sort field: user_id, granted_by, expires_at, created_at, updated_at
     * @param sortOrder sort direction: asc, desc
     * @return {@code {items, total, page, page_size}}
     */
    @GetMapping("/roles/{role_id}/users")
    public ResponseModel<Object> listRoleUsers(
            @PathVariable("role_id") String roleId,
            @RequestParam(value = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(value = "page_size", defaultValue = "20") @Min(1) @Max(200) int pageSize,
            @RequestParam(value = "search", required = false) @Size(max = 256) String search,
            @RequestParam(value = "sort_by", required = false) String sortBy,
            @RequestParam(value = "sort_order", required = false) String sortOrder) {
        RoleUserListQuery query = new RoleUserListQuery(page, pageSize, search, sortBy, sortOrder);
        return ok(authzService.listRoleUsers(roleId, query).orElseThrow(AuthzRouters::roleNotFound));
    }

    /**
     * Adds or updates assignments of a role in bulk with a shared expiry.
     *
     * @param roleId role id
     * @param body request body
     * @param user current user
     * @return the role view
     */
    @PostMapping("/roles/{role_id}/users")
    public ResponseModel<Object> assignRoleUsers(@PathVariable("role_id") String roleId,
            @Valid @RequestBody RoleUserAssignBody body, @RequestAttribute(USER_ATTR) CurrentUser user) {
        Optional<Map<String, Object>> role;
        try {
            role = authzService.assignRoleUsers(roleId, body.userIds(), operatorId(user), body.expiresAt());
        } catch (IllegalArgumentException exc) {
            throw badRequest(exc);
        }
        return ok(role.orElseThrow(AuthzRouters::roleNotFound));
    }

    /**
     * Replaces the full, non-expiring assignment list of a role.
     *
     * @param roleId role id
     * @param body request body
     * @param user current user
     * @return the role view
     */
    @PutMapping("/roles/{role_id}/users")
    public ResponseModel<Object> replaceRoleUsers(@PathVariable("role_id") String roleId,
            @Valid @RequestBody RoleUsersBody body, @RequestAttribute(USER_ATTR) CurrentUser user) {
        return ok(authzService.replaceRoleUsers(roleId, body.userIds(), operatorId(user))
                .orElseThrow(AuthzRouters::roleNotFound));
    }

    /** Python string ordering (by code point) for {@code sorted(permissions)}. */
    private static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }
}
