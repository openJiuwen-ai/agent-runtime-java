/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Port of the role-related cases of tests/unit_tests/manager/test_cluster_role_import_export.py and
 * test_standalone_import_export.py, exercised directly against manager_server/core/import_export/roles.py logic
 * on a SQLite temp file.
 *
 * @since 2026-12-18
 */
class RolesTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private AuthzService authz;
    private Roles roles;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("roles.db").toString());
        handler.connect();
        handler.initTable(AuthzModels.AUTHZ_PERMISSION_TABLE_DEF);
        handler.initTable(AuthzModels.AUTHZ_ROLE_TABLE_DEF);
        handler.initTable(AuthzModels.AUTHZ_ROLE_PERMISSION_TABLE_DEF);
        handler.initTable(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF);
        authz = new AuthzService(handler, CLOCK);
        roles = new Roles(CLOCK);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private Map<String, Object> createRole(String roleId, String scope) {
        return authz.createRole(new AuthzService.RoleCreateParams(roleId, "Cluster Reader",
                "Role dependency round trip", scope, List.of(), "test-operator"));
    }

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    private static List<Map<String, Object>> users(String... ids) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : ids) {
            out.add(row("user_id", id));
        }
        return out;
    }

    @Test
    void collectRolesForUsers_assignedRole_exportsOnlyDirectUserAssignments() {
        // Given
        Map<String, Object> role = createRole("cluster_reader", "user");
        authz.assignRoleUsers("cluster_reader", List.of("cluster-direct-user", "unrelated-role-user"),
                "test-operator", null);

        // When
        RoleRows rows = roles.collectRolesForUsers(handler, Set.of("cluster-direct-user"));

        // Then
        assertThat(rows.roles()).containsExactly(row(
                "role_id", "cluster_reader",
                "name", role.get("name"),
                "description", role.get("description"),
                "scope", "user",
                "is_system", false,
                "enabled", true));
        assertThat(rows.permissions()).isEmpty();
        assertThat(rows.assignments()).containsExactly(
                row("role_id", "cluster_reader", "user_id", "cluster-direct-user", "expires_at", null));
        assertThat(rows.sheets()).extracting(SheetData::name)
                .containsExactly("40_Roles", "41_RolePermissions", "42_RoleAssignments");
    }

    @Test
    void collectRolesByIds_missingRole_raisesLookupError() {
        // Given / When / Then
        assertThatThrownBy(() -> roles.collectRolesByIds(handler, List.of(" ghost ")))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("role not found: ghost");
    }

    @Test
    void decodeRoleSheets_partialOrMissingSheets_followRequiredFlag() {
        // Given
        RoleRows exported = new RoleRows(List.of(), List.of(), List.of());
        List<SheetData> partial = new ArrayList<>(exported.sheets());
        partial.remove(2);
        WorkbookData partialWorkbook = new WorkbookData("cluster", "c", "C", partial);
        WorkbookData legacy = new WorkbookData("cluster", "c", "C", List.of());

        // When / Then
        assertThatThrownBy(() -> Roles.decodeRoleSheets(partialWorkbook, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("incomplete role sheet set; missing: 42_RoleAssignments");
        assertThat(Roles.decodeRoleSheets(legacy, false).present()).isFalse();
        assertThatThrownBy(() -> Roles.decodeRoleSheets(legacy, true))
                .hasMessage("missing required role sheets: 40_Roles / 41_RolePermissions / 42_RoleAssignments");
    }

    @Test
    void rolePreflightActions_deletedRole_reportsCreateForRoleAndAssignment() {
        // Given
        createRole("cluster_reader", "user");
        authz.assignRoleUsers("cluster_reader", List.of("u1"), "test-operator", null);
        RoleRows exported = roles.collectRolesForUsers(handler, Set.of("u1"));
        authz.deleteRole("cluster_reader", "test-operator");

        // When
        List<Map<String, Object>> actions = roles.rolePreflightActions(handler, users("u1"), exported);
        int[] created = roles.applyRoleRows(handler, exported, "test-operator");

        // Then
        assertThat(actions).extracting(a -> a.get("object_type") + ":" + a.get("action"))
                .containsExactly("authz_role:create", "authz_role_user:create");
        assertThat(created).containsExactly(1, 1);
        assertThat(authz.getRole("cluster_reader")).get()
                .satisfies(restored -> assertThat(restored.get("name")).isEqualTo("Cluster Reader"));
        assertThat(handler.get(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
                Map.of("role_id", "cluster_reader", "user_id", "u1"))).isPresent();
        assertThat(roles.rolePreflightActions(handler, users("u1"), exported))
                .extracting(a -> a.get("action")).containsExactly("reuse", "reuse");
    }

    @Test
    void rolePreflightActions_adminScopeEffectiveAssignment_addsWarning() {
        // Given
        RoleRows rows = new RoleRows(
                List.of(row("role_id", "ops", "name", "Ops", "description", null, "scope", "admin",
                        "is_system", false, "enabled", true)),
                List.of(),
                List.of(row("role_id", "ops", "user_id", "u1", "expires_at", null),
                        row("role_id", "ops", "user_id", "u2",
                                "expires_at", LocalDateTime.of(2020, 1, 1, 0, 0))));

        // When
        List<Map<String, Object>> actions = roles.rolePreflightActions(handler, users("u1", "u2"), rows);

        // Then
        assertThat(actions).extracting(a -> a.get("object_id") + ":" + a.get("action")).containsExactly(
                "ops:create", "ops|u1:create", "ops|u1:warning", "ops|u2:create");
        assertThat(actions.get(2).get("detail")).isEqualTo("import creates an effective admin-scope role assignment");
    }

    @Test
    void rolePreflightActions_workbookProblems_reportedLikePython() {
        // Given
        RoleRows rows = new RoleRows(
                List.of(row("role_id", "r1", "name", "R", "scope", "user"),
                        row("role_id", "r1", "name", "R", "scope", "user"),
                        row("role_id", "", "name", "X"),
                        row("role_id", "bad id", "name", "", "scope", "root", "is_system", "yes")),
                List.of(row("role_id", "ghost", "permission_id", "p1"),
                        row("role_id", "r1", "permission_id", "missing-perm")),
                List.of(row("role_id", "r1", "user_id", "nobody"),
                        row("role_id", "r1", "user_id", "u1", "expires_at", "not-a-date")));

        // When
        List<Map<String, Object>> actions = roles.rolePreflightActions(handler, users("u1"), rows);

        // Then
        assertThat(actions).extracting(a -> a.get("object_type") + "|" + a.get("object_id") + "|"
                + a.get("action") + "|" + a.get("detail")).containsExactly(
                "authz_role|r1|conflict|duplicate relationship at decoded row 3",
                "authz_role|row:4|missing_dependency|missing business key column(s): role_id",
                "authz_role_permission|ghost|p1|missing_dependency|"
                        + "permission binding references a role absent from 40_Roles",
                "authz_permission|missing-perm|missing_dependency|"
                        + "permission required by role r1 is missing or disabled",
                "authz_role|r1|create|",
                "authz_role|bad id|conflict|" + actions.get(5).get("detail"),
                "authz_role|bad id|conflict|system roles may only be reused",
                "authz_role_user|r1|nobody|missing_dependency|"
                        + "assignment references a role or user absent from the workbook",
                "authz_role_user|r1|u1|conflict|Invalid isoformat string: 'not-a-date'");
        // str(pydantic.ValidationError): header, then one "field\n  message [type=..., input_value=...]" block
        // per error in field order (the version-specific documentation URL lines are not reproduced).
        assertThat((String) actions.get(5).get("detail"))
                .startsWith("invalid role configuration: 3 validation errors for RoleCreateBody\nrole_id\n"
                        + "  String should match pattern '^[A-Za-z0-9_-]+$' [type=string_pattern_mismatch, "
                        + "input_value='bad id', input_type=str]")
                .contains("\nname\n  String should have at least 1 character [type=string_too_short, "
                        + "input_value='', input_type=str]")
                .contains("\nscope\n  Input should be 'admin' or 'user' [type=literal_error, "
                        + "input_value='root', input_type=str]");
    }

    @Test
    void applyRoleRows_disabledRoleWithExpiry_createsDisabledRoleAndUtcExpiry() {
        // Given
        RoleRows rows = new RoleRows(
                List.of(row("role_id", "r2", "name", null, "scope", null, "enabled", "false")),
                List.of(),
                List.of(row("role_id", "r2", "user_id", "u1", "expires_at", "2030-01-02T03:04:05Z")));

        // When
        int[] created = roles.applyRoleRows(handler, rows, "op");

        // Then
        assertThat(created).containsExactly(1, 1);
        Map<String, Object> role = authz.getRole("r2").orElseThrow();
        assertThat(role.get("name")).isEqualTo("r2");
        assertThat(role.get("scope")).isEqualTo("admin");
        assertThat(role.get("enabled")).isEqualTo(false);
        Map<String, Object> assignment = handler.get(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
                Map.of("role_id", "r2", "user_id", "u1")).orElseThrow();
        assertThat(assignment.get("granted_by")).isEqualTo("op");
        Object expires = assignment.get("expires_at");
        OffsetDateTime expected = OffsetDateTime.of(2030, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);
        if (expires instanceof OffsetDateTime odt) {
            assertThat(odt.toInstant()).isEqualTo(expected.toInstant());
        } else {
            assertThat(expires).isEqualTo(expected.toLocalDateTime());
        }
    }
}
