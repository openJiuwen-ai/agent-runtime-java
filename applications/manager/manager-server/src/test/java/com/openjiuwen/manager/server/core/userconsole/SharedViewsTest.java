/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Port of manager_server/tests/unit_tests/test_shared_views_column_order.py, plus the account checks of
 * {@code initialize_user_access} that run before any database access.
 *
 * @since 2026-12-18
 */
class SharedViewsTest {
    @ParameterizedTest
    @ValueSource(strings = {"postgresql", "mysql", "mariadb"})
    void createViewStatements_agentResourceView_appendsNewColumnsAtEnd(String dialect) {
        // Given / When
        List<String> statements = SharedViews.createViewStatements(dialect, null);
        String sql = statements.get(statements.size() - 1);
        // Then
        assertThat(sql).contains("AS upload_local_skill", "AS allow_custom_connector", "AS allow_skill_publish");
        assertThat(sql.indexOf("AS upload_local_skill")).isLessThan(sql.indexOf("AS allow_custom_connector"));
        assertThat(sql.indexOf("AS allow_custom_connector")).isLessThan(sql.indexOf("AS allow_skill_publish"));
        String selectList = sql.split(" FROM ", 2)[0];
        assertThat(selectList.stripTrailing()).endsWith("AS allow_skill_publish");
    }

    @Test
    void createViewStatements_mysqlAndPostgres_securityAndSchemaPrefix() {
        // Given / When
        List<String> mysql = SharedViews.createViewStatements("mysql", null);
        List<String> postgres = SharedViews.createViewStatements("postgresql", "tenant");

        // Then
        assertThat(mysql).hasSize(5).allSatisfy(sql -> assertThat(sql).startsWith(
                "CREATE OR REPLACE SQL SECURITY DEFINER VIEW "));
        assertThat(mysql.get(0)).isEqualTo("CREATE OR REPLACE SQL SECURITY DEFINER VIEW `user_access_instance` AS "
                + "SELECT cluster_id, cluster_name, gateway_host AS gateway_http, gateway_host AS gateway_ws "
                + "FROM `instance_info`");
        assertThat(postgres.get(1)).isEqualTo("CREATE OR REPLACE VIEW \"tenant\".\"user_access_instance_grant\" AS "
                + "SELECT cluster_id, subject_type, subject_id, login_policy, enabled, expires_at "
                + "FROM \"tenant\".\"instance_grant\"");
        assertThat(postgres.get(4)).endsWith("FROM \"tenant\".\"instance_agent_resource\" r "
                + "LEFT JOIN \"tenant\".\"agent_template\" t ON t.template_id = r.ref_template_id");
    }

    @Test
    void createViewStatements_unsupportedDialect_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> SharedViews.createViewStatements("sqlite", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("User backend projections require PostgreSQL or MySQL/MariaDB");
    }

    @Test
    void initializeUserAccess_noAccountConfigured_noop() {
        // Given
        DbHandler handler = mock(DbHandler.class);

        // When
        new SharedViews(new MockEnvironment()).initializeUserAccess(handler);

        // Then
        verifyNoInteractions(handler);
    }

    @ParameterizedTest
    @ValueSource(strings = {"root", "Postgres", "1reader", "bad-name", "a234567890123456789012345678901234"})
    void initializeUserAccess_sharedOrInvalidAccount_rejected(String username) {
        // Given
        MockEnvironment env = new MockEnvironment()
                .withProperty("WEB_SERVER_DB_USER", username)
                .withProperty("WEB_SERVER_DB_PASSWORD", "secret");

        // When / Then
        assertThatThrownBy(() -> new SharedViews(env).initializeUserAccess(mock(DbHandler.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A separate user-plane account and password are required");
    }

    @Test
    void initializeUserAccess_missingPassword_rejected() {
        // Given
        MockEnvironment env = new MockEnvironment().withProperty("WEB_SERVER_DB_USER", "web_reader");

        // When / Then
        assertThatThrownBy(() -> new SharedViews(env).initializeUserAccess(mock(DbHandler.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A separate user-plane account and password are required");
    }

    @Test
    void initializeUserAccess_nonSqlHandler_rejected() {
        // Given
        MockEnvironment env = new MockEnvironment()
                .withProperty("WEB_SERVER_DB_USER", "web_reader")
                .withProperty("WEB_SERVER_DB_PASSWORD", "secret");

        // When / Then
        assertThatThrownBy(() -> new SharedViews(env).initializeUserAccess(mock(DbHandler.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("User-plane database initialization requires MySQL/MariaDB or PostgreSQL");
    }
}
