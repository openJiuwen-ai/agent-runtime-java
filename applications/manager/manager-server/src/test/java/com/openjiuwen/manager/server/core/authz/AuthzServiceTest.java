/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.authz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.manager.server.schemas.PermissionListQuery;
import com.openjiuwen.manager.server.schemas.RoleListQuery;
import com.openjiuwen.manager.server.schemas.RoleUserListQuery;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of manager_server/core/authz/service.py {@code AuthzService}.
 *
 * <p>Ports the service-level checks of tests/unit_tests/test_management_authentication.py
 * ({@code test_local_roles_not_identity_admin_and_permission_boundaries}: local roles, enable/disable, expiry,
 * replacement) and the role round trip of tests/unit_tests/manager/test_cluster_role_import_export.py, on a SQLite
 * temp file instead of the full FastAPI app.
 *
 * @since 2026-12-18
 */
class AuthzServiceTest {
    private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private AuthzService service;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("authz.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition def : AuthzModels.AUTHZ_TABLE_DEFINITIONS) {
            handler.initTable(def);
        }
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        new Service(clock).seedAuthzDefaults(handler);
        service = new AuthzService(handler, clock);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private Map<String, Object> createRole(String roleId, String scope, List<String> permissionIds) {
        return service.createRole(new AuthzService.RoleCreateParams(roleId, " " + roleId + " name ", null, scope,
                permissionIds, "admin"));
    }

    private static AuthzService.RoleUpdateParams enabled(boolean value) {
        return new AuthzService.RoleUpdateParams(null, null, null, value, null, "admin");
    }

    private static Map<String, Object> keys(String roleId, String userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role_id", roleId);
        out.put("user_id", userId);
        return out;
    }

    @Test
    void permissionBoundaries_localAdminScopeRole_grantsAdminButNotOtherPermissions() {
        // Given a custom admin-scope role with quota:read assigned to "regular"
        createRole("reader", "admin", List.of("quota:read"));
        service.assignRoleUsers("reader", List.of("regular"), "admin", null);

        // When / Then: admin-scope role counts as platform admin, but no IAM/write permission is implied
        assertThat(service.isPlatformAdmin("regular")).isTrue();
        assertThat(service.permissionsForUser("regular")).containsExactly("quota:read");
        assertThat(service.hasPermission(Map.of("user_id", "regular"), "iam:role:read")).isFalse();
        assertThat(service.hasPermission(Map.of("user_id", "regular"), "quota:read")).isTrue();
        assertThat(service.hasPermission(Map.of("user_id", ""), "quota:read")).isFalse();
        assertThat(service.hasManagerAccess("regular")).isTrue();

        // When the role is disabled
        service.updateRole("reader", enabled(false));

        // Then it no longer counts
        assertThat(service.isPlatformAdmin("regular")).isFalse();
        assertThat(service.permissionsForUser("regular")).isEmpty();

        // When re-enabled but the assignment expired one second ago
        service.updateRole("reader", enabled(true));
        handler.update("authz_role_user", keys("reader", "regular"),
                Map.of("expires_at", OffsetDateTime.ofInstant(NOW.minusSeconds(1), ZoneOffset.UTC)));

        // Then the expired assignment is ignored
        assertThat(service.isPlatformAdmin("regular")).isFalse();

        // When the assignment list is replaced with an empty one
        service.replaceRoleUsers("reader", List.of(), "admin");

        // Then the assignment row is gone
        assertThat(handler.get("authz_role_user", keys("reader", "regular"))).isEmpty();
        assertThat(service.isPlatformAdmin("regular")).isFalse();
    }

    @Test
    void isPlatformAdmin_seededAdminUser_true() {
        // Given the seeded admin assignment
        // When / Then
        assertThat(service.isPlatformAdmin("admin")).isTrue();
        assertThat(service.roleIdsForUser("admin")).containsExactly("platform_admin");
        assertThat(service.listUsersWithPermission(" approval:act ")).containsExactly("admin");
        assertThat(service.listUsersWithPermission(" ")).isEmpty();
        assertThat(service.listUsersWithPermission("missing")).isEmpty();
    }

    @Test
    void hasManagerAccess_userScopeRoleWithoutPermissions_false() {
        // Given a user-scope role without permissions
        createRole("viewer", "user", List.of());
        service.assignRoleUsers("viewer", List.of("u1"), "admin", null);

        // When / Then
        assertThat(service.isPlatformAdmin("u1")).isFalse();
        assertThat(service.hasManagerAccess("u1")).isFalse();
        assertThat(service.roleIdsForUser("u1")).containsExactly("viewer");
    }

    @Test
    void createRole_validRole_returnsViewWithStrippedNameAndSortedPermissions() {
        // Given / When
        Map<String, Object> role = createRole("reader", "admin", List.of("quota:write", "quota:read", "quota:read"));

        // Then
        assertThat(role.get("role_id")).isEqualTo("reader");
        assertThat(role.get("name")).isEqualTo("reader name");
        assertThat(role.get("description")).isNull();
        assertThat(role.get("is_system")).isEqualTo(false);
        assertThat(role.get("enabled")).isEqualTo(true);
        assertThat(role.get("permission_ids")).isEqualTo(List.of("quota:read", "quota:write"));
        assertThat(role.get("user_ids")).isEqualTo(List.of());
        assertThat(role.get("assignee_count")).isEqualTo(0);
        assertThat((String) role.get("created_at")).isEqualTo("2026-06-01T00:00:00Z");
        assertThat(role.keySet()).containsExactly("role_id", "name", "description", "scope", "is_system", "enabled",
                "permission_ids", "user_ids", "assignee_count", "created_at", "updated_at");
    }

    @Test
    void createRole_invalidInput_throwsPythonValueErrorMessages() {
        // Given / When / Then
        assertThatThrownBy(() -> createRole("bad id", "admin", List.of()))
                .hasMessage("role_id must use letters, digits, underscore or hyphen");
        assertThatThrownBy(() -> service.createRole(new AuthzService.RoleCreateParams("r1", "  ", null, "admin",
                List.of(), "admin"))).hasMessage("name is required");
        assertThatThrownBy(() -> service.createRole(new AuthzService.RoleCreateParams("r1", "x".repeat(129), null,
                "admin", List.of(), "admin"))).hasMessage("name must be at most 128 characters");
        assertThatThrownBy(() -> createRole("r1", "other", List.of()))
                .hasMessage("scope must be one of ['admin', 'user']");
        assertThatThrownBy(() -> createRole("platform_admin", "admin", List.of()))
                .hasMessage("role_id already exists");
        assertThatThrownBy(() -> createRole("r1", "admin", List.of("nope")))
                .hasMessage("permission not found or disabled: nope");
        assertThatThrownBy(() -> createRole("r1", "user", List.of("quota:read")))
                .hasMessage("permission scope mismatch: quota:read");
        assertThat(service.getRole("r1")).isEmpty();
    }

    @Test
    void updateRole_systemRole_rejectsPermissionAndEnabledChanges() {
        // Given the seeded system role
        // When / Then
        assertThatThrownBy(() -> service.updateRole("platform_admin",
                new AuthzService.RoleUpdateParams(null, null, null, null, List.of(), "admin")))
                .hasMessage("system role permissions cannot be modified");
        assertThatThrownBy(() -> service.updateRole("platform_admin", enabled(false)))
                .hasMessage("system role enabled cannot be modified");
        assertThatThrownBy(() -> service.deleteRole("platform_admin", "admin"))
                .hasMessage("system role cannot be deleted");
        assertThat(service.updateRole("missing", enabled(true))).isEmpty();
    }

    @Test
    void updateRole_scopeChangeWithIncompatiblePermissions_throwsMismatch() {
        // Given an admin role bound to an admin permission
        createRole("reader", "admin", List.of("quota:read"));

        // When / Then switching scope without new permissions validates the existing bindings
        assertThatThrownBy(() -> service.updateRole("reader",
                new AuthzService.RoleUpdateParams(null, null, "user", null, null, "admin")))
                .hasMessage("permission scope mismatch: quota:read");

        // When switching scope together with an empty permission list
        Map<String, Object> updated = service.updateRole("reader",
                new AuthzService.RoleUpdateParams(" New ", "  ", "user", null, List.of(), "admin")).orElseThrow();

        // Then
        assertThat(updated.get("scope")).isEqualTo("user");
        assertThat(updated.get("name")).isEqualTo("New");
        assertThat(updated.get("description")).isNull();
        assertThat(updated.get("permission_ids")).isEqualTo(List.of());
    }

    @Test
    void deleteRole_customRole_removesBindingsAndAssignments() {
        // Given a custom role with a binding and an assignment
        createRole("reader", "admin", List.of("quota:read"));
        service.assignRoleUsers("reader", List.of("u1"), "admin", null);

        // When
        boolean deleted = service.deleteRole("reader", "admin");

        // Then
        assertThat(deleted).isTrue();
        assertThat(handler.listRecords("authz_role_permission", Map.of("role_id", "reader"), 100, 0)).isEmpty();
        assertThat(handler.listRecords("authz_role_user", Map.of("role_id", "reader"), 100, 0)).isEmpty();
        assertThat(service.deleteRole("reader", "admin")).isFalse();
    }

    @Test
    void assignRoleUsers_expiryAndBlankIds_validatesAndUpserts() {
        // Given a custom role
        createRole("reader", "admin", List.of());

        // When / Then: blank ids only, past expiry and unknown role
        assertThatThrownBy(() -> service.assignRoleUsers("reader", List.of(" ", ""), "admin", null))
                .hasMessage("user_ids is required");
        assertThatThrownBy(() -> service.assignRoleUsers("reader", List.of("u1"), "admin",
                OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC))).hasMessage("expires_at must be in the future");
        assertThat(service.assignRoleUsers("missing", List.of("u1"), "admin", null)).isEmpty();

        // When assigning with a future expiry, then re-assigning without one
        OffsetDateTime future = OffsetDateTime.parse("2026-07-01T08:00:00+08:00");
        Map<String, Object> role = service.assignRoleUsers("reader", List.of(" u2 ", "u1", "u1"), "op",
                future).orElseThrow();

        // Then both users are active and the expiry is stored
        assertThat(role.get("user_ids")).isEqualTo(List.of("u1", "u2"));
        Map<String, Object> users = service.listRoleUsers("reader", null).orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) users.get("items");
        assertThat(items).extracting(m -> m.get("expires_at")).containsOnly("2026-07-01T00:00:00Z");
        assertThat(items).extracting(m -> m.get("granted_by")).containsOnly("op");

        service.assignRoleUsers("reader", List.of("u1"), "op2", null);
        assertThat(handler.get("authz_role_user", keys("reader", "u1")).orElseThrow().get("expires_at")).isNull();
    }

    @Test
    void replaceRoleUsers_expiredAssignmentSelectedAgain_reactivatesWithoutExpiry() {
        // Given an expired assignment for u1 and an active one for u2
        createRole("reader", "admin", List.of());
        service.assignRoleUsers("reader", List.of("u1", "u2"), "admin", null);
        handler.update("authz_role_user", keys("reader", "u1"),
                Map.of("expires_at", OffsetDateTime.ofInstant(NOW.minusSeconds(60), ZoneOffset.UTC)));

        // When
        Map<String, Object> role = service.replaceRoleUsers("reader", List.of("u1", " u3 ", ""), "op")
                .orElseThrow();

        // Then u2 is removed, u3 added and u1 reactivated
        assertThat(role.get("user_ids")).isEqualTo(List.of("u1", "u3"));
        Map<String, Object> u1 = handler.get("authz_role_user", keys("reader", "u1")).orElseThrow();
        assertThat(u1.get("expires_at")).isNull();
        assertThat(u1.get("granted_by")).isEqualTo("op");
        assertThat(service.replaceRoleUsers("missing", List.of(), "op")).isEmpty();
    }

    @Test
    void listRoles_searchSortAndPaging_appliedOnServer() {
        // Given three custom roles plus the system role
        createRole("alpha", "admin", List.of());
        createRole("beta", "user", List.of());
        createRole("gamma", "user", List.of());

        // When listing with default order
        Map<String, Object> all = service.listRoles(null);

        // Then system roles come first, then role_id ascending
        assertThat(all.get("total")).isEqualTo(4);
        assertThat(all.get("page")).isEqualTo(1);
        assertThat(all.get("page_size")).isEqualTo(20);
        assertThat(ids(all)).containsExactly("platform_admin", "alpha", "beta", "gamma");

        // When filtering by scope, sorting desc by role_id and paging
        Map<String, Object> paged = service.listRoles(new RoleListQuery(2, 1, null, "user", null, "role_id",
                "desc"));
        assertThat(paged.get("total")).isEqualTo(2);
        assertThat(ids(paged)).containsExactly("beta");

        // When searching and clamping an oversized page size
        Map<String, Object> searched = service.listRoles(new RoleListQuery(0, 500, null, null, "GAM", null,
                null));
        assertThat(searched.get("page")).isEqualTo(1);
        assertThat(searched.get("page_size")).isEqualTo(200);
        assertThat(ids(searched)).containsExactly("gamma");

        // When the page is beyond the end
        assertThat(ids(service.listRoles(new RoleListQuery(9, 20, null, null, null, null, null)))).isEmpty();
    }

    @Test
    void listPermissions_filtersAndSearch_sortedByPermissionId() {
        // Given seeded permissions
        // When
        List<Map<String, Object>> quota = service.listPermissions(new PermissionListQuery(true, "admin", "quota"));
        List<Map<String, Object>> none = service.listPermissions(new PermissionListQuery(null, "user", null));

        // Then
        assertThat(quota).extracting(m -> m.get("permission_id")).containsExactly("quota:read", "quota:write");
        assertThat(quota.get(0).keySet()).containsExactly("permission_id", "name", "description", "resource_type",
                "action", "scope", "enabled");
        assertThat(none).isEmpty();
        assertThat(service.listPermissions(null)).hasSize(8);
    }

    @Test
    void listRoleUsers_unknownRoleOrSearch_returnsEmptyOrFiltered() {
        // Given
        createRole("reader", "admin", List.of());
        service.assignRoleUsers("reader", List.of("alice", "bob"), "carol", null);

        // When / Then
        assertThat(service.listRoleUsers("missing", null)).isEmpty();
        Map<String, Object> result = service.listRoleUsers("reader",
                new RoleUserListQuery(1, 20, "ALI", null, null)).orElseThrow();
        assertThat(result.get("total")).isEqualTo(1);
        Map<String, Object> byGrantor = service.listRoleUsers("reader",
                new RoleUserListQuery(1, 20, "carol", "user_id", "desc")).orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) byGrantor.get("items");
        assertThat(items).extracting(m -> m.get("user_id")).containsExactly("bob", "alice");
        assertThat(items.get(0).keySet()).containsExactly("role_id", "user_id", "granted_by", "expires_at",
                "created_at", "created_by", "updated_at", "updated_by");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> ids(Map<String, Object> page) {
        return ((List<Map<String, Object>>) page.get("items")).stream().map(m -> m.get("role_id")).toList();
    }
}
