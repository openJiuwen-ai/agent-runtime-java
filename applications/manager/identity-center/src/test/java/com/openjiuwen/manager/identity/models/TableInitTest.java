/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.models;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

/**
 * Tests for {@link TableInit} and {@link IdentityModels} (port of identity_center/models/table_init.py and
 * identity_models.py; the seeding half of tests/unit_tests/test_seed_defaults.py is ported in
 * {@code core.auth.ServiceTest}, this class covers its {@code init_all_tables} step on a temporary SQLite file).
 *
 * @since 2026-12-18
 */
class TableInitTest {
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    @BeforeEach
    void open() {
        handler = new SQLiteHandler(tmp.resolve("identity.db").toString());
        handler.initDatabase();
        handler.connect();
    }

    @AfterEach
    void close() {
        handler.disconnect();
    }

    @Test
    void identityTableDefinitions_order_matchesPython() {
        // Given / When
        List<String> names = IdentityModels.IDENTITY_TABLE_DEFINITIONS.stream().map(TableDefinition::tableName)
                .collect(Collectors.toList());

        // Then
        assertThat(names).containsExactly("identity_user", "auth_identity", "auth_session", "identity_org",
                "identity_user_org_membership", "auth_jwt_signing_key", "federation_connection",
                "federated_identity", "federation_role_mapping", "federation_login_state", "federation_login_code");
        assertThat(IdentityModels.NO_ORG_GROUP_ID).isEqualTo("__none__");
    }

    @Test
    void initAllTables_freshDatabase_createsEveryTableWithItsColumns() {
        // Given: an empty SQLite identity database
        // When
        new TableInit().initAllTables(handler);

        // Then: every table exists with exactly the declared columns (reserve1..5 where Python adds them)
        for (TableDefinition def : IdentityModels.IDENTITY_TABLE_DEFINITIONS) {
            assertThat(handler.hasTable(def.tableName())).as(def.tableName()).isTrue();
            assertThat(handler.inspectColumnNames(def.tableName())).as(def.tableName())
                    .containsExactlyInAnyOrderElementsOf(def.getColumnNames());
        }
        assertThat(handler.inspectColumnNames("identity_user")).containsExactlyInAnyOrder("id", "user_id",
                "display_name", "is_admin", "status", "created_at", "updated_at", "reserve1", "reserve2",
                "reserve3", "reserve4", "reserve5");
        assertThat(handler.inspectColumnNames("auth_session")).containsExactlyInAnyOrder("id", "refresh_token",
                "user_id", "expires_at", "data", "created_at", "updated_at");
        assertThat(handler.inspectColumnNames("federation_connection")).contains("connection_id", "provider_type",
                "issuer", "group_id", "name", "default_role", "status", "reserve5");
    }

    @Test
    void initAllTables_namedIndexes_useThePythonNames() {
        // Given / When
        new TableInit().initAllTables(handler);

        // Then
        Map<String, Object> subject = indexNamed("federated_identity", "uq_federated_identity_subject");
        assertThat(subject.get("column_names")).isEqualTo(List.of("identity_key"));
        assertThat(subject.get("unique")).isEqualTo(Boolean.TRUE);
        Map<String, Object> rule = indexNamed("federation_role_mapping", "uq_federation_role_mapping_rule");
        assertThat(rule.get("column_names"))
                .isEqualTo(List.of("connection_id", "claim_name", "claim_value", "local_role"));
    }

    @Test
    void initAllTables_secondRun_isIdempotentAndKeepsRows() {
        // Given: tables with one user
        TableInit init = new TableInit();
        init.initAllTables(handler);
        handler.create("identity_user", user("admin"));

        // When
        init.initAllTables(handler);

        // Then
        assertThat(handler.countRecords("identity_user")).isEqualTo(1);
        assertThat(handler.get("identity_user", Map.of("user_id", "admin"))).isPresent()
                .get().satisfies(row -> assertThat(row.get("status")).isEqualTo("active"));
    }

    @Test
    void initAllTables_uniqueUserId_rejectsDuplicates() {
        // Given
        new TableInit().initAllTables(handler);
        handler.create("identity_user", user("dup"));

        // When / Then: user_id is unique
        assertThatThrownBy(() -> handler.create("identity_user", user("dup"))).isInstanceOf(RuntimeException.class);
    }

    @Test
    void initAllTables_membershipPair_isUnique() {
        // Given
        new TableInit().initAllTables(handler);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", "u");
        row.put("group_id", "g");
        row.put("created_at", NOW);
        row.put("updated_at", NOW);
        handler.create("identity_user_org_membership", row);

        // When / Then: (user_id, group_id) is a unique index
        assertThatThrownBy(() -> handler.create("identity_user_org_membership", row))
                .isInstanceOf(RuntimeException.class);
    }

    private Map<String, Object> indexNamed(String table, String name) {
        return handler.inspectIndexes(table).stream().filter(ix -> name.equals(ix.get("name"))).findFirst()
                .orElseThrow(() -> new AssertionError("index " + name + " missing on " + table));
    }

    private static Map<String, Object> user(String userId) {
        // status omitted: the column default "active" applies
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", userId);
        row.put("display_name", userId);
        row.put("is_admin", false);
        row.put("created_at", NOW);
        row.put("updated_at", NOW);
        return row;
    }
}
