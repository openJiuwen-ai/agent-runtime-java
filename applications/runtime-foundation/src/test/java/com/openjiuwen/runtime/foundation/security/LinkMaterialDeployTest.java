/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of foundation/tests/unit_tests/test_link_material_deploy.py (the optional real MySQL/PostgreSQL
 * restore protocol test needs dedicated local databases and is not ported).
 *
 * @since 2026-12-18
 */
class LinkMaterialDeployTest {
    private static Map<String, Object> settings() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("NAMESPACE", "cert-test");
        settings.put("GATEWAY_NAME", "jiuwenclaw-gateway");
        settings.put("AGENT_RUNTIME_NAME", "jiuwenclaw-agent-runtime");
        settings.put("GATEWAY_CONFIG_HTTP_PORT", "8775");
        settings.put("AGENT_RUNTIME_PORT", "8091");
        settings.put("AGENT_SERVER_NAME", "jiuwenclaw-agentserver");
        settings.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        return settings;
    }

    /** Worker whose database connection must never be opened. */
    private static final class ForbiddenConnect extends LinkMaterialDeploy {
        @Override
        protected HikariDataSource connect(Map<String, Object> settings, String role, boolean initialize) {
            throw new AssertionError("the certificate database must not be opened");
        }
    }

    private static Map<String, Object> message(Map<String, Object> settings, String action) {
        Map<String, Object> message = new HashMap<>();
        message.put("settings", settings);
        message.put("action", action);
        return message;
    }

    @Test
    void run_workerError_loggedWithoutPrivateParameters() {
        // Given a dispatch failure carrying private text
        LinkMaterialDeploy worker = new LinkMaterialDeploy() {
            @Override
            public Map<String, Object> dispatch(Map<String, Object> message) {
                throw new IllegalArgumentException("PRIVATE KEY and database-password must not be printed");
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        // When
        int code = worker.run(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        // Then
        assertThat(code).isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8))
                .isEqualTo("mTLS deployment stopped: IllegalArgumentException\n");
    }

    @Test
    void dispatch_databaseFailure_reportsOnlyStageAndDriverCode() {
        // Given a connect failure with SQL, password and message
        LinkMaterialDeploy worker = new LinkMaterialDeploy() {
            @Override
            protected HikariDataSource connect(Map<String, Object> settings, String role, boolean initialize)
                    throws SQLException {
                throw new SQLException("SELECT PRIVATE KEY password=database-password unknown private database",
                        "42000", 1049);
            }
        };
        Map<String, Object> config = settings();
        config.put("GATEWAY_DB_NAME", "gateway_test");
        config.put("RUNTIME_DB_NAME", "runtime_test");
        // When / Then
        assertThatThrownBy(() -> worker.dispatch(message(config, "ensure")))
                .isInstanceOf(LinkProfileError.class)
                .hasMessage("Gateway database initialization failed (SQLException, database_code=1049)")
                .hasMessageNotContaining("PRIVATE KEY")
                .hasMessageNotContaining("database-password")
                .hasMessageNotContaining("unknown private database");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<none>", "off", "observe"})
    void dispatch_withoutExplicitEnforce_rejected(String mode) {
        // Given
        Map<String, Object> config = new HashMap<>();
        if (!"<none>".equals(mode)) {
            config.put("JIUWENSWARM_LINK_MTLS_MODE", mode);
        }
        // When / Then
        assertThatThrownBy(() -> new ForbiddenConnect().dispatch(message(config, "ensure")))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("explicit enforce");
    }

    @ParameterizedTest
    @CsvSource(value = {"GATEWAY_DB_NAME,<null>", "GATEWAY_DB_NAME,''", "RUNTIME_DB_NAME,<null>",
        "RUNTIME_DB_NAME,'   '"}, nullValues = "<null>")
    void dispatch_unresolvedDatabaseNames_rejectedBeforeConnect(String key, String value) {
        // Given
        Map<String, Object> config = new HashMap<>();
        config.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        config.put("GATEWAY_DB_NAME", "gateway_test");
        config.put("RUNTIME_DB_NAME", "runtime_test");
        config.put(key, value);
        // When / Then
        assertThatThrownBy(() -> new ForbiddenConnect().dispatch(message(config, "ensure")))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining(key);
    }

    @Test
    void dispatch_imports_returnsHelperScript() throws Exception {
        // When
        Map<String, Object> result = new ForbiddenConnect().dispatch(message(settings(), "imports"));
        // Then
        assertThat(result.get("ready")).isEqualTo(true);
        assertThat((String) result.get("helper_code")).contains("def synchronize(source, destination):");
    }

    @Test
    void deploymentPlan_settings_endpointsAndSans() {
        // When
        Map<String, Object> plan = LinkMaterialDeploy.deploymentPlan(settings());
        // Then
        assertThat(PyJson.dumps(plan.get("endpoints"), false))
                .isEqualTo("{\"gateway\": \"jiuwenclaw-gateway:8775\", "
                        + "\"runtime\": \"jiuwenclaw-agent-runtime:8091\"}");
        assertThat(PyCompat.asMap(plan.get("sans")).get("agentserver"))
                .isEqualTo(java.util.List.of("*.jiuwenclaw-agentserver.cert-test.svc.cluster.local"));
    }
}
