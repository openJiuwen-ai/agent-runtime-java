/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.authz;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of manager_server/core/authz/service.py module functions ({@code seed_authz_defaults} and the pure
 * helpers) ported to {@link Service}.
 *
 * @since 2026-12-18
 */
class ServiceTest {
    private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("authz.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition def : AuthzModels.AUTHZ_TABLE_DEFINITIONS) {
            handler.initTable(def);
        }
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static Service service() {
        return new Service(Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private List<String> column(DbHandler h, String table, Map<String, ?> filters, String column) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> r : h.listRecords(table, filters, 1000, 0)) {
            out.add(String.valueOf(r.get(column)));
        }
        out.sort(String::compareTo);
        return out;
    }

    @Test
    void seedAuthzDefaults_emptyDatabase_seedsPermissionsRoleBindingsAndAdmin() {
        // Given an empty database
        // When
        service().seedAuthzDefaults(handler);

        // Then every permission seed, the platform admin role, its bindings and the admin assignment exist
        assertThat(column(handler, "authz_permission", Map.of(), "permission_id")).containsExactly(
                "approval:act", "approval:read", "deployment:execute", "deployment:read", "iam:role:read",
                "iam:role:write", "quota:read", "quota:write");
        Map<String, Object> role = handler.get("authz_role", Map.of("role_id", "platform_admin")).orElseThrow();
        assertThat(role.get("is_system")).isEqualTo(Boolean.TRUE);
        assertThat(role.get("enabled")).isEqualTo(Boolean.TRUE);
        assertThat(role.get("scope")).isEqualTo("admin");
        assertThat(role.get("name")).isEqualTo("\u5e73\u53f0\u7ba1\u7406\u5458");
        assertThat(column(handler, "authz_role_permission", Map.of("role_id", "platform_admin"), "permission_id"))
                .hasSize(Service.PERMISSION_SEEDS.size());
        Map<String, Object> admin = handler.get("authz_role_user",
                row("role_id", "platform_admin", "user_id", "admin")).orElseThrow();
        assertThat(admin.get("expires_at")).isNull();
        assertThat(admin.get("granted_by")).isEqualTo("system");
    }

    @Test
    void seedAuthzDefaults_runTwiceWithLegacyCodes_isIdempotentAndRemovesDeprecated() {
        // Given a seeded database plus the legacy iam:role:assign permission bound to a custom role
        service().seedAuthzDefaults(handler);
        LocalDateTime ts = LocalDateTime.of(2026, 1, 1, 0, 0);
        handler.create("authz_permission", row("permission_id", "iam:role:assign", "name", "x",
                "resource_type", "iam", "action", "assign", "scope", "admin", "enabled", true,
                "created_at", ts, "updated_at", ts));
        handler.create("authz_role_permission", row("role_id", "custom", "permission_id", "iam:role:assign",
                "created_at", ts, "updated_at", ts));
        handler.update("authz_permission", Map.of("permission_id", "quota:read"), Map.of("enabled", false));

        // When
        service().seedAuthzDefaults(handler);

        // Then legacy codes and bindings are gone, seeds are re-enabled and nothing is duplicated
        assertThat(handler.get("authz_permission", Map.of("permission_id", "iam:role:assign"))).isEmpty();
        assertThat(handler.listRecords("authz_role_permission", Map.of("permission_id", "iam:role:assign"),
                100, 0)).isEmpty();
        assertThat(handler.get("authz_permission", Map.of("permission_id", "quota:read")).orElseThrow()
                .get("enabled")).isEqualTo(Boolean.TRUE);
        assertThat(handler.countRecords("authz_permission", Map.of())).isEqualTo(8L);
        assertThat(handler.countRecords("authz_role_user", Map.of())).isEqualTo(1L);
    }

    @Test
    void activeAssignment_expiryVariants_matchesPythonRules() {
        // Given a clock at NOW
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        // When / Then
        assertThat(Service.activeAssignment(row("expires_at", null), clock)).isTrue();
        assertThat(Service.activeAssignment(row(), clock)).isTrue();
        assertThat(Service.activeAssignment(row("expires_at", LocalDateTime.of(2026, 6, 2, 0, 0)), clock)).isTrue();
        assertThat(Service.activeAssignment(row("expires_at", LocalDateTime.of(2026, 6, 1, 0, 0)), clock))
                .isFalse();
        assertThat(Service.activeAssignment(row("expires_at", "2026-06-02T00:00:00+00:00"), clock)).isTrue();
        assertThat(Service.activeAssignment(row("expires_at", "2026-05-31 00:00:00"), clock)).isFalse();
        assertThat(Service.activeAssignment(row("expires_at", "not-a-date"), clock)).isFalse();
        assertThat(Service.activeAssignment(row("expires_at", 12345), clock)).isFalse();
    }

    @Test
    void sortRoleItems_noSortSpec_putsSystemRolesFirstThenRoleId() {
        // Given unsorted role views
        List<Map<String, Object>> items = new ArrayList<>(List.of(
                row("role_id", "b", "is_system", false),
                row("role_id", "z", "is_system", true),
                row("role_id", "a", "is_system", false)));

        // When
        Service.sortRoleItems(items, null, null);

        // Then
        assertThat(items).extracting(m -> m.get("role_id")).containsExactly("z", "a", "b");
    }

    @Test
    void sortRoleItems_descByNameWithNulls_treatsNullAsEmptyAndTieBreaksByRoleId() {
        // Given roles with equal and missing names
        List<Map<String, Object>> items = new ArrayList<>(List.of(
                row("role_id", "a", "name", "Same"),
                row("role_id", "b", "name", null),
                row("role_id", "c", "name", "Same")));

        // When
        Service.sortRoleItems(items, " name ", "DESC");

        // Then descending (name, role_id)
        assertThat(items).extracting(m -> m.get("role_id")).containsExactly("c", "a", "b");
    }

    @Test
    void sortRoleUserItems_invalidField_fallsBackToUserId() {
        // Given an unsupported sort field
        List<Map<String, Object>> items = new ArrayList<>(List.of(row("user_id", "u2"), row("user_id", "u1")));

        // When
        Service.sortRoleUserItems(items, "role_id", "asc");

        // Then
        assertThat(items).extracting(m -> m.get("user_id")).containsExactly("u1", "u2");
    }

    @Test
    void matchesRoleSearch_caseInsensitiveNeedle_matchesAnyField() {
        // Given / When / Then
        Map<String, Object> role = row("role_id", "reader", "name", "Quota Reader", "description", null);
        assertThat(Service.matchesRoleSearch(role, "  QUOTA ")).isTrue();
        assertThat(Service.matchesRoleSearch(role, "writer")).isFalse();
        assertThat(Service.matchesRoleSearch(role, "   ")).isTrue();
        assertThat(Service.matchesRoleUserSearch(row("user_id", "u1", "granted_by", "Admin"), "admin")).isTrue();
    }
}
