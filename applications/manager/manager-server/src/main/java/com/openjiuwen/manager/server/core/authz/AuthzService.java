/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.authz;

import static com.openjiuwen.manager.server.core.authz.Service.CAP;
import static com.openjiuwen.manager.server.core.authz.Service.PERMISSION_TABLE;
import static com.openjiuwen.manager.server.core.authz.Service.PLATFORM_ADMIN_ROLE_ID;
import static com.openjiuwen.manager.server.core.authz.Service.ROLE_ID_RE;
import static com.openjiuwen.manager.server.core.authz.Service.ROLE_PERMISSION_TABLE;
import static com.openjiuwen.manager.server.core.authz.Service.ROLE_TABLE;
import static com.openjiuwen.manager.server.core.authz.Service.ROLE_USER_TABLE;
import static com.openjiuwen.manager.server.core.authz.Service.VALID_SCOPES;
import static com.openjiuwen.manager.server.core.authz.Service.VALID_SCOPES_TEXT;
import static com.openjiuwen.manager.server.core.authz.Service.g;
import static com.openjiuwen.manager.server.core.authz.Service.pyStr;
import static com.openjiuwen.manager.server.core.authz.Service.textOrEmpty;
import static com.openjiuwen.manager.server.core.authz.Service.truthy;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.PermissionListQuery;
import com.openjiuwen.manager.server.schemas.RoleListQuery;
import com.openjiuwen.manager.server.schemas.RoleUserListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/authz/service.py {@code AuthzService}.
 *
 * <p>Role, permission and assignment management plus permission resolution. Python builds one instance per call
 * ({@code AuthzService(handler)}); Java callers may do the same with {@link #AuthzService(DbHandler)} or inject
 * the Spring bean (constructed with the application {@link DbHandler}).
 *
 * <p>Python {@code ValueError} is raised as {@link IllegalArgumentException} with the same message; Python
 * {@code None} results are {@link Optional#empty()}.
 *
 * @since 2026-12-18
 */
@org.springframework.stereotype.Service
public class AuthzService {
    private static final Logger LOG = LoggerFactory.getLogger(AuthzService.class);

    private static final int MAX_NAME_LENGTH = 128;

    private static final int MAX_PAGE_SIZE = 200;

    private static final List<String> MANAGER_ACCESS_SUFFIXES = List.of(":read", ":write", ":act", ":assign");

    private final DbHandler h;

    private final Clock clock;

    /**
     * Creates the service on a database handler with the system UTC clock.
     *
     * @param handler database handler
     */
    @Autowired
    public AuthzService(DbHandler handler) {
        this(handler, Clock.systemUTC());
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler database handler
     * @param clock clock giving {@code utc_now()}
     */
    public AuthzService(DbHandler handler, Clock clock) {
        this.h = Objects.requireNonNull(handler, "handler");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Python {@code str(getattr(user, "user_id", "") or "")}: reads the user id of the current-user object
     * produced by the auth guards (a record/bean with {@code userId()}/{@code getUserId()}, a {@code user_id}
     * field, or a map with a {@code user_id} key).
     *
     * @param user current user, may be null
     * @return the user id, empty when absent
     */
    public static String userIdOf(Object user) {
        if (user == null) {
            return "";
        }
        if (user instanceof Map) {
            return textOrEmpty(((Map<?, ?>) user).get("user_id"));
        }
        for (String name : List.of("userId", "getUserId", "user_id")) {
            Optional<Object> value = invokeAccessor(user, name);
            if (value.isPresent()) {
                return textOrEmpty(value.get());
            }
        }
        for (String name : List.of("userId", "user_id")) {
            Optional<Object> value = readField(user, name);
            if (value.isPresent()) {
                return textOrEmpty(value.get());
            }
        }
        return "";
    }

    private static Optional<Object> invokeAccessor(Object target, String name) {
        try {
            Method method = target.getClass().getMethod(name);
            if (!method.trySetAccessible()) {
                return Optional.empty();
            }
            return Optional.of(Objects.requireNonNullElse(method.invoke(target), ""));
        } catch (ReflectiveOperationException exc) {
            LOG.trace("user object has no accessor {}: {}", name, exc.toString());
            return Optional.empty();
        }
    }

    private static Optional<Object> readField(Object target, String name) {
        try {
            Field field = target.getClass().getField(name);
            return Optional.of(Objects.requireNonNullElse(field.get(target), ""));
        } catch (ReflectiveOperationException exc) {
            LOG.trace("user object has no field {}: {}", name, exc.toString());
            return Optional.empty();
        }
    }

    private boolean active(Map<String, ?> row) {
        return Service.activeAssignment(row, clock);
    }

    private static boolean enabledOf(Map<String, ?> row) {
        return truthy(g(row, "enabled", Boolean.TRUE));
    }

    /**
     * Lists permissions; filtering and search happen on the server.
     *
     * @param query filters, may be null
     * @return permission views sorted by permission id
     */
    public List<Map<String, Object>> listPermissions(PermissionListQuery query) {
        PermissionListQuery q = query == null ? new PermissionListQuery(null, null, null) : query;
        Map<String, Object> filters = new LinkedHashMap<>();
        if (q.enabled() != null) {
            filters.put("enabled", q.enabled());
        }
        if (q.scope() != null) {
            filters.put("scope", q.scope());
        }
        List<Map<String, Object>> rows = h.listRecords(PERMISSION_TABLE, filters, CAP, 0);
        String searchQuery = q.search() == null ? "" : q.search().strip();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (searchQuery.isEmpty() || Service.matchesPermissionSearch(row, searchQuery)) {
                items.add(Service.permissionOut(row));
            }
        }
        items.sort((a, b) -> Service.compareCodePoints(pyStr(a.get("permission_id")),
                pyStr(b.get("permission_id"))));
        return items;
    }

    /**
     * Resolves the enabled permission codes of a user through active assignments of enabled roles.
     *
     * @param userId user id
     * @return permission ids
     */
    public Set<String> permissionsForUser(String userId) {
        List<Map<String, Object>> assignments = h.listRecords(ROLE_USER_TABLE, filter("user_id", userId), CAP, 0);
        List<String> roleIds = new ArrayList<>();
        for (Map<String, Object> assignment : assignments) {
            if (!active(assignment)) {
                continue;
            }
            String roleId = textOrEmpty(g(assignment, "role_id"));
            Optional<Map<String, Object>> role = h.get(ROLE_TABLE, filter("role_id", roleId));
            if (role.isPresent() && enabledOf(role.get())) {
                roleIds.add(roleId);
            }
        }
        Set<String> result = new LinkedHashSet<>();
        for (String roleId : roleIds) {
            List<Map<String, Object>> bindings = h.listRecords(ROLE_PERMISSION_TABLE, filter("role_id", roleId),
                    CAP, 0);
            for (Map<String, Object> binding : bindings) {
                String permissionId = textOrEmpty(g(binding, "permission_id"));
                Optional<Map<String, Object>> permission = h.get(PERMISSION_TABLE,
                        filter("permission_id", permissionId));
                if (permission.isPresent() && enabledOf(permission.get())) {
                    result.add(permissionId);
                }
            }
        }
        return result;
    }

    /**
     * Role ids of the active assignments of enabled roles, de-duplicated and sorted.
     *
     * @param userId user id
     * @return sorted role ids
     */
    public List<String> roleIdsForUser(String userId) {
        List<Map<String, Object>> rows = h.listRecords(ROLE_USER_TABLE, filter("user_id", userId), CAP, 0);
        Set<String> result = new TreeSet<>(Service::compareCodePoints);
        for (Map<String, Object> row : rows) {
            if (!active(row)) {
                continue;
            }
            String roleId = textOrEmpty(g(row, "role_id"));
            Optional<Map<String, Object>> role = h.get(ROLE_TABLE, filter("role_id", roleId));
            if (role.isPresent() && enabledOf(role.get())) {
                result.add(roleId);
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * Decides only on local role assignments; {@code identity_user.is_admin} is no longer read.
     *
     * @param user current user (see {@link #userIdOf(Object)})
     * @param permissionId permission code
     * @return whether the user holds the permission
     */
    public boolean hasPermission(Object user, String permissionId) {
        String userId = userIdOf(user);
        if (userId.isEmpty()) {
            return false;
        }
        return permissionsForUser(userId).contains(permissionId);
    }

    /**
     * Returns the users that hold the given permission code through enabled roles (de-duplicated, sorted).
     *
     * @param permissionId permission code
     * @return sorted user ids
     */
    public List<String> listUsersWithPermission(String permissionId) {
        String pid = permissionId == null ? "" : permissionId.strip();
        if (pid.isEmpty()) {
            return List.of();
        }
        Optional<Map<String, Object>> permission = h.get(PERMISSION_TABLE, filter("permission_id", pid));
        if (permission.isEmpty() || !enabledOf(permission.get())) {
            return List.of();
        }
        List<Map<String, Object>> bindings = h.listRecords(ROLE_PERMISSION_TABLE, filter("permission_id", pid),
                CAP, 0);
        Set<String> userIds = new TreeSet<>(Service::compareCodePoints);
        for (Map<String, Object> binding : bindings) {
            String roleId = textOrEmpty(g(binding, "role_id")).strip();
            if (roleId.isEmpty()) {
                continue;
            }
            Optional<Map<String, Object>> role = h.get(ROLE_TABLE, filter("role_id", roleId));
            if (role.isEmpty() || !enabledOf(role.get())) {
                continue;
            }
            for (String userId : userIdsForRole(roleId)) {
                if (!userId.isEmpty()) {
                    userIds.add(userId);
                }
            }
        }
        return new ArrayList<>(userIds);
    }

    /**
     * Whether the user holds an enabled role of scope {@code admin} (custom admin roles count too).
     *
     * @param userId user id
     * @return whether an admin-scope role is held
     */
    public boolean hasAdminScopeRole(String userId) {
        for (String roleId : roleIdsForUser(userId)) {
            Optional<Map<String, Object>> role = h.get(ROLE_TABLE, filter("role_id", roleId));
            if (role.isPresent() && "admin".equals(textOrEmpty(g(role.get(), "scope")))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Platform management eligibility: the preset {@code platform_admin} role or any admin-scope role.
     *
     * @param userId user id
     * @return whether the user is a platform administrator
     */
    public boolean isPlatformAdmin(String userId) {
        List<String> roleIds = roleIdsForUser(userId);
        if (roleIds.contains(PLATFORM_ADMIN_ROLE_ID)) {
            return true;
        }
        return hasAdminScopeRole(userId);
    }

    /**
     * Whether the user may enter the management surface: platform administrator, or any product permission.
     *
     * @param userId user id
     * @return whether manager access is granted
     */
    public boolean hasManagerAccess(String userId) {
        if (isPlatformAdmin(userId)) {
            return true;
        }
        for (String permission : permissionsForUser(userId)) {
            for (String suffix : MANAGER_ACCESS_SUFFIXES) {
                if (permission.endsWith(suffix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private List<String> permissionIdsForRole(String roleId) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : h.listRecords(ROLE_PERMISSION_TABLE, filter("role_id", roleId), CAP, 0)) {
            out.add(pyStr(g(row, "permission_id")));
        }
        out.sort(Service::compareCodePoints);
        return out;
    }

    private List<String> userIdsForRole(String roleId) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : h.listRecords(ROLE_USER_TABLE, filter("role_id", roleId), CAP, 0)) {
            if (active(row)) {
                out.add(pyStr(g(row, "user_id")));
            }
        }
        out.sort(Service::compareCodePoints);
        return out;
    }

    private Map<String, Object> roleOut(Map<String, Object> row) {
        String roleId = pyStr(g(row, "role_id"));
        List<String> userIds = userIdsForRole(roleId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role_id", roleId);
        out.put("name", g(row, "name"));
        out.put("description", g(row, "description"));
        out.put("scope", g(row, "scope"));
        out.put("is_system", truthy(g(row, "is_system", Boolean.FALSE)));
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        out.put("permission_ids", permissionIdsForRole(roleId));
        out.put("user_ids", userIds);
        out.put("assignee_count", userIds.size());
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }

    private static Map<String, Object> page(List<Map<String, Object>> items, int requestedPage,
            int requestedPageSize) {
        int page = Math.max(requestedPage, 1);
        int pageSize = Math.min(Math.max(requestedPageSize, 1), MAX_PAGE_SIZE);
        int total = items.size();
        long offset = (long) (page - 1) * pageSize;
        int from = (int) Math.min(offset, total);
        int to = (int) Math.min(offset + pageSize, total);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", new ArrayList<>(items.subList(from, to)));
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Lists roles; filtering, search, sorting and paging happen on the server.
     *
     * @param query filters, may be null
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listRoles(RoleListQuery query) {
        RoleListQuery q = query == null ? new RoleListQuery(null, null, null, null, null, null, null) : query;
        Map<String, Object> filters = new LinkedHashMap<>();
        if (q.enabled() != null) {
            filters.put("enabled", q.enabled());
        }
        if (q.scope() != null) {
            filters.put("scope", q.scope());
        }
        List<Map<String, Object>> rows = h.listRecords(ROLE_TABLE, filters, CAP, 0);
        String searchQuery = q.search() == null ? "" : q.search().strip();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (searchQuery.isEmpty() || Service.matchesRoleSearch(row, searchQuery)) {
                items.add(roleOut(row));
            }
        }
        Service.sortRoleItems(items, q.sortBy(), q.sortOrder());
        return page(items, q.page(), q.pageSize());
    }

    /**
     * Reads one role view.
     *
     * @param roleId role id
     * @return role view or empty when the role does not exist
     */
    public Optional<Map<String, Object>> getRole(String roleId) {
        return h.get(ROLE_TABLE, filter("role_id", roleId)).map(this::roleOut);
    }

    /**
     * Lists the users assigned to a role; filtering, search, sorting and paging happen on the server.
     *
     * @param roleId role id
     * @param query filters, may be null
     * @return {@code {items, total, page, page_size}} or empty when the role does not exist
     */
    public Optional<Map<String, Object>> listRoleUsers(String roleId, RoleUserListQuery query) {
        if (h.get(ROLE_TABLE, filter("role_id", roleId)).isEmpty()) {
            return Optional.empty();
        }
        RoleUserListQuery q = query == null ? new RoleUserListQuery(null, null, null, null, null) : query;
        List<Map<String, Object>> rows = h.listRecords(ROLE_USER_TABLE, filter("role_id", roleId), CAP, 0);
        String searchQuery = q.search() == null ? "" : q.search().strip();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (searchQuery.isEmpty() || Service.matchesRoleUserSearch(row, searchQuery)) {
                items.add(Service.roleUserOut(row));
            }
        }
        Service.sortRoleUserItems(items, q.sortBy(), q.sortOrder());
        return Optional.of(page(items, q.page(), q.pageSize()));
    }

    private List<String> validatePermissionIds(String scope, List<String> permissionIds) {
        Set<String> unique = new TreeSet<>(Service::compareCodePoints);
        unique.addAll(permissionIds);
        for (String permissionId : unique) {
            Optional<Map<String, Object>> row = h.get(PERMISSION_TABLE, filter("permission_id", permissionId));
            if (row.isEmpty() || !enabledOf(row.get())) {
                throw new IllegalArgumentException("permission not found or disabled: " + permissionId);
            }
            if (!Objects.equals(g(row.get(), "scope"), scope)) {
                throw new IllegalArgumentException("permission scope mismatch: " + permissionId);
            }
        }
        return new ArrayList<>(unique);
    }

    private void replacePermissions(String roleId, List<String> permissionIds, String operatorId) {
        List<Map<String, Object>> existing = h.listRecords(ROLE_PERMISSION_TABLE, filter("role_id", roleId),
                CAP, 0);
        Set<String> existingIds = new TreeSet<>(Service::compareCodePoints);
        for (Map<String, Object> row : existing) {
            existingIds.add(pyStr(g(row, "permission_id")));
        }
        Set<String> targetIds = new TreeSet<>(Service::compareCodePoints);
        targetIds.addAll(permissionIds);
        for (String permissionId : existingIds) {
            if (!targetIds.contains(permissionId)) {
                h.delete(ROLE_PERMISSION_TABLE, twoKeys("role_id", roleId, "permission_id", permissionId));
            }
        }
        OffsetDateTime now = Utils.utcNow(clock);
        for (String permissionId : targetIds) {
            if (existingIds.contains(permissionId)) {
                continue;
            }
            Map<String, Object> values = twoKeys("role_id", roleId, "permission_id", permissionId);
            values.put("created_at", now);
            values.put("created_by", operatorId);
            values.put("updated_at", now);
            values.put("updated_by", operatorId);
            h.create(ROLE_PERMISSION_TABLE, values);
        }
    }

    private static String validName(String raw) {
        String name = raw.strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("name is required");
        }
        if (name.length() > MAX_NAME_LENGTH && name.codePointCount(0, name.length()) > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("name must be at most 128 characters");
        }
        return name;
    }

    /**
     * Creates a custom role with its permission bindings.
     *
     * @param params role attributes and operator
     * @return the created role view
     * @throws IllegalArgumentException on invalid input (Python {@code ValueError})
     */
    public Map<String, Object> createRole(RoleCreateParams params) {
        String roleId = params.roleId() == null ? "" : params.roleId().strip();
        if (!ROLE_ID_RE.matcher(roleId).matches()) {
            throw new IllegalArgumentException("role_id must use letters, digits, underscore or hyphen");
        }
        String name = validName(params.name() == null ? "" : params.name());
        String scope = params.scope();
        if (scope == null || !VALID_SCOPES.contains(scope)) {
            throw new IllegalArgumentException("scope must be one of " + VALID_SCOPES_TEXT);
        }
        if (h.get(ROLE_TABLE, filter("role_id", roleId)).isPresent()) {
            throw new IllegalArgumentException("role_id already exists");
        }
        List<String> permissions = validatePermissionIds(scope,
                params.permissionIds() == null ? List.of() : params.permissionIds());
        OffsetDateTime now = Utils.utcNow(clock);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("role_id", roleId);
        values.put("name", name);
        values.put("description", Utils.stripOptional(params.description()));
        values.put("scope", scope);
        values.put("is_system", Boolean.FALSE);
        values.put("enabled", Boolean.TRUE);
        values.put("created_at", now);
        values.put("created_by", params.operatorId());
        values.put("updated_at", now);
        values.put("updated_by", params.operatorId());
        h.create(ROLE_TABLE, values);
        replacePermissions(roleId, permissions, params.operatorId());
        return getRole(roleId).orElseGet(LinkedHashMap::new);
    }

    /**
     * Updates a role; {@code null} fields of the params are left unchanged.
     *
     * @param roleId role id
     * @param params changes and operator
     * @return the updated role view or empty when the role does not exist
     * @throws IllegalArgumentException on invalid input (Python {@code ValueError})
     */
    public Optional<Map<String, Object>> updateRole(String roleId, RoleUpdateParams params) {
        Optional<Map<String, Object>> found = h.get(ROLE_TABLE, filter("role_id", roleId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = found.get();
        boolean isSystem = truthy(g(row, "is_system", Boolean.FALSE));
        if (isSystem && params.permissionIds() != null) {
            throw new IllegalArgumentException("system role permissions cannot be modified");
        }
        if (isSystem && params.enabled() != null) {
            throw new IllegalArgumentException("system role enabled cannot be modified");
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("updated_at", Utils.utcNow(clock));
        updates.put("updated_by", params.operatorId());
        if (params.name() != null) {
            updates.put("name", validName(params.name()));
        }
        if (params.description() != null) {
            updates.put("description", Utils.stripOptional(params.description()));
        }
        String targetScope = pyStr(g(row, "scope"));
        String scope = params.scope();
        if (scope != null) {
            if (!VALID_SCOPES.contains(scope)) {
                throw new IllegalArgumentException("scope must be one of " + VALID_SCOPES_TEXT);
            }
            targetScope = scope;
            updates.put("scope", scope);
        }
        if (params.enabled() != null) {
            updates.put("enabled", params.enabled());
        }
        if (params.permissionIds() != null) {
            List<String> permissions = validatePermissionIds(targetScope, params.permissionIds());
            replacePermissions(roleId, permissions, params.operatorId());
        } else if (scope != null && !scope.equals(g(row, "scope"))) {
            validatePermissionIds(targetScope, permissionIdsForRole(roleId));
        }
        h.update(ROLE_TABLE, filter("role_id", roleId), updates);
        return getRole(roleId);
    }

    /**
     * Deletes a custom role with its permission bindings and assignments.
     *
     * @param roleId role id
     * @param operatorId operator user id
     * @return whether the role was deleted ({@code false} when it does not exist)
     * @throws IllegalArgumentException when the role is a system role
     */
    public boolean deleteRole(String roleId, String operatorId) {
        Optional<Map<String, Object>> row = h.get(ROLE_TABLE, filter("role_id", roleId));
        if (row.isEmpty()) {
            return false;
        }
        if (truthy(g(row.get(), "is_system", Boolean.FALSE))) {
            throw new IllegalArgumentException("system role cannot be deleted");
        }
        h.delete(ROLE_PERMISSION_TABLE, filter("role_id", roleId));
        h.delete(ROLE_USER_TABLE, filter("role_id", roleId));
        boolean deleted = h.delete(ROLE_TABLE, filter("role_id", roleId));
        if (deleted) {
            LOG.info("authz role deleted operator_id={} role_id={}", operatorId, roleId);
        }
        return deleted;
    }

    /**
     * Adds or updates assignments of a role in bulk; all share one expiry time.
     *
     * @param roleId role id
     * @param userIds user ids (blank entries are ignored)
     * @param operatorId operator user id
     * @param expiresAt shared expiry, null for no expiry
     * @return the role view or empty when the role does not exist
     * @throws IllegalArgumentException when no user id is given or the expiry is not in the future
     */
    public Optional<Map<String, Object>> assignRoleUsers(String roleId, List<String> userIds, String operatorId,
            OffsetDateTime expiresAt) {
        if (h.get(ROLE_TABLE, filter("role_id", roleId)).isEmpty()) {
            return Optional.empty();
        }
        Set<String> targetIds = new TreeSet<>(Service::compareCodePoints);
        for (String userId : userIds == null ? List.<String>of() : userIds) {
            String stripped = pyStr(userId).strip();
            if (!stripped.isEmpty()) {
                targetIds.add(stripped);
            }
        }
        if (targetIds.isEmpty()) {
            throw new IllegalArgumentException("user_ids is required");
        }
        // OffsetDateTime is always aware, so Python's naive -> UTC normalisation is already applied.
        OffsetDateTime normalizedExpires = expiresAt;
        if (normalizedExpires != null && !normalizedExpires.isAfter(Utils.utcNow(clock))) {
            throw new IllegalArgumentException("expires_at must be in the future");
        }

        OffsetDateTime now = Utils.utcNow(clock);
        List<String> createdIds = new ArrayList<>();
        List<String> updatedIds = new ArrayList<>();
        for (String targetUserId : targetIds) {
            Map<String, Object> filters = twoKeys("role_id", roleId, "user_id", targetUserId);
            if (h.get(ROLE_USER_TABLE, filters).isEmpty()) {
                Map<String, Object> values = new LinkedHashMap<>(filters);
                values.put("granted_by", operatorId);
                values.put("expires_at", normalizedExpires);
                values.put("created_at", now);
                values.put("created_by", operatorId);
                values.put("updated_at", now);
                values.put("updated_by", operatorId);
                h.create(ROLE_USER_TABLE, values);
                createdIds.add(targetUserId);
            } else {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("granted_by", operatorId);
                values.put("expires_at", normalizedExpires);
                values.put("updated_at", now);
                values.put("updated_by", operatorId);
                h.update(ROLE_USER_TABLE, filters, values);
                updatedIds.add(targetUserId);
            }
        }
        LOG.info("authz role assignment changed operator_id={} role_id={} created_user_ids={} "
                + "updated_user_ids={} expires_at={}", operatorId, roleId, Service.reprList(createdIds),
                Service.reprList(updatedIds), pyStr(Utils.isoDatetime(normalizedExpires)));
        return getRole(roleId);
    }

    /**
     * Replaces the full, non-expiring assignment list of a role.
     *
     * @param roleId role id
     * @param userIds the complete user id list (blank entries are ignored)
     * @param operatorId operator user id
     * @return the role view or empty when the role does not exist
     */
    public Optional<Map<String, Object>> replaceRoleUsers(String roleId, List<String> userIds, String operatorId) {
        if (h.get(ROLE_TABLE, filter("role_id", roleId)).isEmpty()) {
            return Optional.empty();
        }
        Set<String> targetIds = new TreeSet<>(Service::compareCodePoints);
        for (String userId : userIds == null ? List.<String>of() : userIds) {
            String stripped = pyStr(userId).strip();
            if (!stripped.isEmpty()) {
                targetIds.add(stripped);
            }
        }
        List<Map<String, Object>> existing = h.listRecords(ROLE_USER_TABLE, filter("role_id", roleId), CAP, 0);
        Set<String> existingIds = new TreeSet<>(Service::compareCodePoints);
        for (Map<String, Object> row : existing) {
            existingIds.add(pyStr(g(row, "user_id")));
        }
        for (String userId : existingIds) {
            if (!targetIds.contains(userId)) {
                h.delete(ROLE_USER_TABLE, twoKeys("role_id", roleId, "user_id", userId));
            }
        }
        OffsetDateTime now = Utils.utcNow(clock);
        for (String userId : targetIds) {
            if (existingIds.contains(userId)) {
                continue;
            }
            Map<String, Object> values = twoKeys("role_id", roleId, "user_id", userId);
            values.put("granted_by", operatorId);
            values.put("expires_at", null);
            values.put("created_at", now);
            values.put("created_by", operatorId);
            values.put("updated_at", now);
            values.put("updated_by", operatorId);
            h.create(ROLE_USER_TABLE, values);
        }
        // This API represents a complete, non-expiring assignment list. If a previously expiring assignment is
        // selected again, make it effective indefinitely instead of silently leaving an expired row in place.
        Set<String> reactivatedIds = new TreeSet<>(Service::compareCodePoints);
        for (String userId : targetIds) {
            if (!existingIds.contains(userId)) {
                continue;
            }
            Map<String, Object> row = firstWithUserId(existing, userId);
            if (g(row, "expires_at") != null) {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("granted_by", operatorId);
                values.put("expires_at", null);
                values.put("updated_at", now);
                values.put("updated_by", operatorId);
                h.update(ROLE_USER_TABLE, twoKeys("role_id", roleId, "user_id", userId), values);
                reactivatedIds.add(userId);
            }
        }
        if (!existingIds.equals(targetIds) || !reactivatedIds.isEmpty()) {
            LOG.info("authz role assignment changed operator_id={} role_id={} before_user_ids={} "
                    + "after_user_ids={} reactivated_user_ids={}", operatorId, roleId,
                    Service.reprList(existingIds), Service.reprList(targetIds), Service.reprList(reactivatedIds));
        }
        return getRole(roleId);
    }

    private static Map<String, Object> firstWithUserId(List<Map<String, Object>> rows, String userId) {
        Map<String, Object> match = Map.of();
        for (Map<String, Object> item : rows) {
            if (pyStr(g(item, "user_id")).equals(userId)) {
                match = item;
                break;
            }
        }
        return match;
    }

    private static Map<String, Object> filter(String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(key, value);
        return out;
    }

    private static Map<String, Object> twoKeys(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(k1, v1);
        out.put(k2, v2);
        return out;
    }

    /**
     * Port of manager_server/core/authz/service.py {@code AuthzService.create_role} keyword arguments.
     *
     * @param roleId role id
     * @param name role name
     * @param description description, may be null
     * @param scope {@code admin} or {@code user}
     * @param permissionIds permission ids to bind
     * @param operatorId operator user id
     */
    public record RoleCreateParams(String roleId, String name, String description, String scope,
            List<String> permissionIds, String operatorId) {
    }

    /**
     * Port of manager_server/core/authz/service.py {@code AuthzService.update_role} keyword arguments.
     *
     * <p>A null component means "leave unchanged".
     *
     * @param name new name
     * @param description new description
     * @param scope new scope
     * @param enabled new enabled flag
     * @param permissionIds full replacement of the permission ids
     * @param operatorId operator user id
     */
    public record RoleUpdateParams(String name, String description, String scope, Boolean enabled,
            List<String> permissionIds, String operatorId) {
    }
}
