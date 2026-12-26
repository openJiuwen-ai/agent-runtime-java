/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link Settings} (port of identity_center/infrastructure/config.py): the same environment variable
 * names and defaults as the pydantic-settings class, and its validators.
 *
 * @since 2026-12-18
 */
class SettingsTest {
    @Test
    void settings_noEnvironment_usesPythonDefaults() {
        // Given / When: no environment variable set
        Settings s = Settings.of(Map.of());

        // Then
        assertThat(s.restHost()).isEqualTo("0.0.0.0");
        assertThat(s.host()).isEqualTo("0.0.0.0");
        assertThat(s.restPort()).isEqualTo(8770);
        assertThat(s.port()).isEqualTo(8770);
        assertThat(s.managerBaseUrl()).isEmpty();
        assertThat(s.dbType()).isEqualTo("sqlite");
        assertThat(s.sqlitePath()).isEqualTo("identity.db");
        assertThat(s.dbHost()).isEqualTo("127.0.0.1");
        assertThat(s.dbPort()).isEqualTo(3306);
        assertThat(s.dbUser()).isEqualTo("root");
        assertThat(s.dbPassword()).isEqualTo("root");
        assertThat(s.dbName()).isEqualTo("identity");
        assertThat(s.pgSchema()).isEqualTo("public");
        assertThat(s.jwtIssuer()).isEqualTo("openjiuwen-identity");
        assertThat(s.jwtAudience()).isEqualTo("openjiuwen");
        assertThat(s.accessTtlSeconds()).isEqualTo(1800);
        assertThat(s.refreshTtlSeconds()).isEqualTo(7 * 24 * 3600);
        assertThat(s.ssoServerUrl()).isEmpty();
        assertThat(s.ssoLoginClientId()).isEmpty();
        assertThat(s.ssoTokenAudience()).isEmpty();
        assertThat(s.federationConfigFile()).isNull();
        assertThat(s.federationOidcIssuer()).isEmpty();
        assertThat(s.federationOidcClientId()).isEmpty();
        assertThat(s.federationOidcFlow()).isEqualTo("server_code");
        assertThat(s.federationOidcSurface()).isEqualTo("user");
        assertThat(s.federationOidcClientSecret()).isNull();
        assertThat(s.federationOidcRedirectUri()).isEmpty();
        assertThat(s.federationOidcCaBundle()).isNull();
        assertThat(s.federationOidcAudience()).isEqualTo("egress_gateway");
        assertThat(s.federationOidcEnabled()).isFalse();
        assertThat(s.federationOidcConnectionId()).isEqualTo("keycloak");
        assertThat(s.federationOidcOrganizationId()).isEqualTo("federated-keycloak");
        assertThat(s.federationOidcName()).isEqualTo("Keycloak");
        assertThat(s.federationDemoEnabled()).isFalse();
        assertThat(s.federationPublicPathPrefix()).isEqualTo("/idp");
        assertThat(s.federationRequestTtlSeconds()).isEqualTo(300);
        assertThat(s.federationCodeTtlSeconds()).isEqualTo(60);
        assertThat(s.federationDemoAdminGroup()).isEqualTo("enterprise-admins");
        assertThat(s.seedAdmin()).isTrue();
        assertThat(s.seedUser1()).isTrue();
        assertThat(s.adminPassword()).isNull();
        assertThat(s.user1Password()).isNull();
    }

    @Test
    void settings_environment_readsPythonVariableNames() {
        // Given
        Map<String, String> env = new HashMap<>();
        env.put("IDENTITY_REST_HOST", "127.0.0.1");
        env.put("IDENTITY_REST_PORT", "9000");
        env.put("MANAGER_WEB_PROXY_TARGET", "http://manager:8765");
        env.put("IDENTITY_DB_TYPE", "postgresql");
        env.put("IDENTITY_DB_PORT", "5432");
        env.put("IDENTITY_ACCESS_TTL", "60");
        env.put("IDENTITY_REFRESH_TTL", "120");
        env.put("IDENTITY_FEDERATION_OIDC_FLOW", "browser_pkce");
        env.put("IDENTITY_FEDERATION_OIDC_SURFACE", "manager");
        env.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", "s3cret");
        env.put("IDENTITY_FEDERATION_DEMO_ENABLED", "YES");
        env.put("IDENTITY_SEED_USER1", "0");
        env.put("IDENTITY_ADMIN_PASSWORD", "pw");
        env.put("IDENTITY_FEDERATION_CONFIG_FILE", "");

        // When
        Settings s = Settings.of(env);

        // Then
        assertThat(s.host()).isEqualTo("127.0.0.1");
        assertThat(s.port()).isEqualTo(9000);
        assertThat(s.managerBaseUrl()).isEqualTo("http://manager:8765");
        assertThat(s.dbType()).isEqualTo("postgresql");
        assertThat(s.dbPort()).isEqualTo(5432);
        assertThat(s.accessTtlSeconds()).isEqualTo(60);
        assertThat(s.refreshTtlSeconds()).isEqualTo(120);
        assertThat(s.federationOidcFlow()).isEqualTo("browser_pkce");
        assertThat(s.federationOidcSurface()).isEqualTo("manager");
        assertThat(s.federationOidcClientSecret()).isEqualTo("s3cret");
        assertThat(s.federationDemoEnabled()).isTrue();
        assertThat(s.seedUser1()).isFalse();
        assertThat(s.adminPassword()).isEqualTo("pw");
        assertThat(s.federationConfigFile()).isEmpty();
        assertThat(s.toString()).doesNotContain("s3cret").doesNotContain("pw,");
    }

    @Test
    void federationOidcSurface_emptyValue_meansUser() {
        // Given: older deployment templates emit an empty value (empty_surface_as_unset)
        Settings s = Settings.of(Map.of("IDENTITY_FEDERATION_OIDC_SURFACE", ""));

        // When / Then
        assertThat(s.federationOidcSurface()).isEqualTo("user");
    }

    @ParameterizedTest
    @ValueSource(strings = {"IDENTITY_SSO_SERVER_URL", "IDENTITY_SSO_LOGIN_CLIENT_ID", "IDENTITY_SSO_TOKEN_AUDIENCE",
        "IDENTITY_FEDERATION_OIDC_ISSUER"})
    void federationOidcEnabled_anyLegacyValue_enables(String name) {
        // Given: one of the four legacy single-connection settings is non-blank
        Settings s = Settings.of(Map.of(name, "https://idp.test"));

        // When / Then
        assertThat(s.federationOidcEnabled()).isTrue();
    }

    @Test
    void federationOidcEnabled_blankValues_disabled() {
        // Given: whitespace only
        Settings s = Settings.of(Map.of("IDENTITY_FEDERATION_OIDC_ISSUER", "   ", "IDENTITY_SSO_SERVER_URL", ""));

        // When / Then
        assertThat(s.federationOidcEnabled()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"IDENTITY_REST_PORT=abc", "IDENTITY_SEED_ADMIN=maybe", "IDENTITY_FEDERATION_OIDC_FLOW=x",
        "IDENTITY_FEDERATION_OIDC_FLOW=", "IDENTITY_FEDERATION_OIDC_SURFACE=admin"})
    void settings_invalidValue_failsLikeValidationError(String assignment) {
        // Given: a value pydantic rejects
        String[] parts = assignment.split("=", 2);

        // When / Then: startup fails naming the variable
        assertThatThrownBy(() -> Settings.of(Map.of(parts[0], parts[1])))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(parts[0]);
    }

    @ParameterizedTest
    @ValueSource(strings = {" 8770 ", "+8770", "8_770", "8770.0", "8770.00", "\t8770\n"})
    void restPort_laxIntegerText_parsesLikePydantic(String value) {
        // Given / When
        Settings s = Settings.of(Map.of("IDENTITY_REST_PORT", value));

        // Then
        assertThat(s.restPort()).isEqualTo(8770);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8770.5", "8770.", "0x10", "8__770", "_8770", "+ 8770", "", "  ", "5e0", "99999999999"})
    void restPort_invalidIntegerText_failsLikeValidationError(String value) {
        // Given / When / Then
        assertThatThrownBy(() -> Settings.of(Map.of("IDENTITY_REST_PORT", value)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("IDENTITY_REST_PORT: Input should be a valid integer");
    }

    @ParameterizedTest
    @ValueSource(strings = {" true", "1 ", "on\n"})
    void seedAdmin_whitespaceAroundBoolean_isRejectedLikePydantic(String value) {
        // Given / When / Then: pydantic does not strip boolean strings
        assertThatThrownBy(() -> Settings.of(Map.of("IDENTITY_SEED_ADMIN", value)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("IDENTITY_SEED_ADMIN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "on", "t", "TRUE", "y", "Yes"})
    void seedAdmin_truthyStrings_parseAsTrue(String value) {
        // Given / When
        Settings s = Settings.of(Map.of("IDENTITY_SEED_ADMIN", value));

        // Then
        assertThat(s.seedAdmin()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "off", "f", "False", "n", "NO"})
    void seedAdmin_falsyStrings_parseAsFalse(String value) {
        // Given / When
        Settings s = Settings.of(Map.of("IDENTITY_SEED_ADMIN", value));

        // Then
        assertThat(s.seedAdmin()).isFalse();
    }
}
