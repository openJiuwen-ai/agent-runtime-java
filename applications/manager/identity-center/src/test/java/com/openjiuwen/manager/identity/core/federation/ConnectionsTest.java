/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig.InvalidConfig;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.service.FederationConnection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of the {@code load_oidc_connections} cases of identity_center/tests/unit_tests/test_oidc_federation.py
 * (the ones that need no network) plus {@code _configured_federations} and the shipped
 * {@code federation.example.json}.
 */
class ConnectionsTest {

    private static final String ISSUER = "https://sso.example.test/realms/customer";
    private static final String CALLBACK = "https://app.example.test/idp/v1/auth/federation/keycloak/callback";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    /** Mirrors the Python {@code _settings(**overrides)} helper; a {@code null} override removes the variable. */
    private static Settings settings(Map<String, String> overrides) {
        Map<String, String> values = new HashMap<>();
        values.put("IDENTITY_FEDERATION_DEMO_ENABLED", "false");
        values.put("IDENTITY_FEDERATION_OIDC_ISSUER", ISSUER);
        values.put("IDENTITY_FEDERATION_OIDC_CLIENT_ID", "identity-center");
        values.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", "unit-test-client-secret");
        values.put("IDENTITY_FEDERATION_OIDC_REDIRECT_URI", CALLBACK);
        values.put("IDENTITY_SEED_ADMIN", "false");
        values.put("IDENTITY_SEED_USER1", "false");
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            if (entry.getValue() == null) {
                values.remove(entry.getKey());
            } else {
                values.put(entry.getKey(), entry.getValue());
            }
        }
        return Settings.of(values);
    }

    private static Settings settings() {
        return settings(Map.of());
    }

    private static Map<String, Object> customer() {
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("connection_id", "customer-one");
        customer.put("issuer", ISSUER);
        customer.put("client_id", "web-one");
        customer.put("organization_id", "customer-one-org");
        customer.put("access_token_audience", "tools");
        return customer;
    }

    private static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(base);
        copy.put(key, value);
        return copy;
    }

    private static void writeConnections(Path path, List<?> connections) {
        try {
            Files.writeString(path, JSON.writeValueAsString(Map.of("connections", connections)),
                    StandardCharsets.UTF_8);
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
    }

    /** Mirrors the Python {@code _connection_file_settings(tmp_path, **overrides)} helper. */
    private Settings connectionFileSettings(Map<String, Object> overrides) {
        Path config = tmp.resolve("connections.json");
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("connection_id", "keycloak");
        connection.put("issuer", ISSUER);
        connection.put("client_id", "identity-center");
        connection.put("organization_id", "federated-keycloak");
        connection.put("access_token_audience", "egress_gateway");
        connection.putAll(overrides);
        writeConnections(config, List.of(connection));
        return settings(Map.of("IDENTITY_FEDERATION_CONFIG_FILE", config.toString()));
    }

    @Test
    void loadOidcConnections_multipleAndInvalidFileConnections_validatesEachAndRejectsDuplicates()
            throws JsonProcessingException {
        // Given
        Path path = tmp.resolve("connections.json");
        Map<String, Object> customer = customer();
        Map<String, Object> second = with(with(customer, "connection_id", "customer-two"), "client_id", "web-two");
        writeConnections(path, List.of(customer, second));
        Settings settings = settings(Map.of("IDENTITY_FEDERATION_CONFIG_FILE", path.toString()));

        // When
        List<OidcConnectionConfig> loaded = Connections.loadOidcConnections(settings);

        // Then
        assertThat(loaded).extracting(OidcConnectionConfig::clientId).containsExactly("web-one", "web-two");
        assertThat(loaded).allSatisfy(c -> {
            assertThat(c.flow()).isEqualTo("browser_pkce");
            assertThat(c.clientSecret()).isNull();
        });
        List<Map<String, Object>> invalids = List.of(
                with(customer, "client_secret", "not-for-browser"),
                with(customer, "flow", "unknown"),
                with(customer, "surface", "unknown"),
                with(customer, "claim_mapping", Map.of("external_subject", "email")));
        for (Map<String, Object> invalid : invalids) {
            writeConnections(path, List.of(invalid));
            assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                    .as(JSON.writeValueAsString(invalid))
                    .isInstanceOf(InvalidConfig.class);
        }
        writeConnections(path, List.of(customer, customer));
        assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unique");
    }

    @Test
    void loadOidcConnections_reservedDemoIdInFile_raisesValueError() {
        // Given
        Path path = tmp.resolve("connections.json");
        writeConnections(path, List.of(with(customer(), "connection_id", "enterprise-demo")));
        Settings settings = settings(Map.of("IDENTITY_FEDERATION_CONFIG_FILE", path.toString()));

        // When / Then
        assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("federation connection IDs must be unique and non-reserved");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<unset>", "", "manager"})
    void loadOidcConnections_environmentSurface_neitherEnablesNorOverridesConnections(String configured) {
        // Given
        Map<String, String> surface = new HashMap<>();
        if (!"<unset>".equals(configured)) {
            surface.put("IDENTITY_FEDERATION_OIDC_SURFACE", configured);
        }
        Map<String, String> disabledValues = new HashMap<>(surface);
        disabledValues.put("IDENTITY_FEDERATION_OIDC_ISSUER", "");

        // When / Then
        assertThat(Connections.loadOidcConnections(settings(disabledValues))).isEmpty();
        Settings shared = withSurface(connectionFileSettings(Map.of()), surface);
        assertThat(Connections.loadOidcConnections(shared).get(0).surface()).isNull();
        Settings restricted = withSurface(connectionFileSettings(Map.of("surface", "user")), surface);
        assertThat(Connections.loadOidcConnections(restricted).get(0).surface()).isEqualTo("user");
    }

    private static Settings withSurface(Settings fileSettings, Map<String, String> surface) {
        Map<String, String> values = new HashMap<>(surface);
        values.put("IDENTITY_FEDERATION_CONFIG_FILE", fileSettings.federationConfigFile());
        return settings(values);
    }

    @Test
    void loadOidcConnections_legacyEnvironmentFlow_keepsSecretRequirement() {
        // Given / When
        OidcConnectionConfig options = Connections.loadOidcConnections(settings()).get(0);

        // Then
        assertThat(options.flow()).isEqualTo("server_code");
        assertThat(options.requireExp()).isFalse();
        Map<String, String> noSecret = new HashMap<>();
        noSecret.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        assertThatThrownBy(() -> Connections.loadOidcConnections(settings(noSecret)))
                .isInstanceOf(InvalidConfig.class)
                .hasMessageContaining("server_code requires");
    }

    @Test
    void loadOidcConnections_connectionFile_precedesSingleCustomerEnvironment() throws IOException {
        // Given
        Path path = tmp.resolve("empty-connections.json");
        Files.writeString(path, "{\"connections\": []}", StandardCharsets.UTF_8);
        Settings settings = settings(Map.of(
                "IDENTITY_FEDERATION_CONFIG_FILE", path.toString(),
                "IDENTITY_FEDERATION_OIDC_FLOW", "browser_pkce",
                "IDENTITY_SSO_LOGIN_CLIENT_ID", "unused-partial-environment"));

        // When / Then: a configured file owns the connection list, including explicit disablement.
        assertThat(Connections.loadOidcConnections(settings)).isEmpty();
    }

    @Test
    void loadOidcConnections_ssoAddress_enablesLoginWithExplicitAudience() {
        // Given
        Settings settings = settings(Map.of(
                "IDENTITY_SSO_SERVER_URL", ISSUER,
                "IDENTITY_SSO_LOGIN_CLIENT_ID", "web-login",
                "IDENTITY_SSO_TOKEN_AUDIENCE", "company-api",
                "IDENTITY_FEDERATION_OIDC_ISSUER", ""));

        // When
        OidcConnectionConfig options = Connections.loadOidcConnections(settings).get(0);

        // Then
        assertThat(settings.federationOidcEnabled()).isTrue();
        assertThat(options.clientId()).isEqualTo("web-login");
        assertThat(options.accessTokenAudience()).isEqualTo("company-api");
        assertThat(options.requireExp()).isTrue();
        assertThat(settings(Map.of("IDENTITY_FEDERATION_OIDC_ISSUER", "")).federationOidcEnabled()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<unset>", "", "   "})
    void loadOidcConnections_ssoWithoutAudience_namesMissingVariable(String audience) {
        // Given
        Map<String, String> values = new HashMap<>();
        values.put("IDENTITY_SSO_SERVER_URL", ISSUER);
        values.put("IDENTITY_SSO_LOGIN_CLIENT_ID", "web-login");
        if (!"<unset>".equals(audience)) {
            values.put("IDENTITY_SSO_TOKEN_AUDIENCE", audience);
        }
        Settings settings = settings(values);

        // When / Then
        assertThat(settings.ssoTokenAudience()).isEqualTo("<unset>".equals(audience) ? "" : audience);
        assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("IDENTITY_SSO_TOKEN_AUDIENCE");
    }

    @Test
    void loadOidcConnections_ssoWithoutLoginClient_namesMissingVariable() {
        // Given
        Settings settings = settings(Map.of(
                "IDENTITY_SSO_SERVER_URL", ISSUER,
                "IDENTITY_SSO_TOKEN_AUDIENCE", "company-api"));

        // When / Then
        assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("IDENTITY_SSO_LOGIN_CLIENT_ID");
    }

    @Test
    void loadOidcConnections_partialSsoSettings_namesEveryMissingVariable() {
        // Given
        Map<String, String> full = new LinkedHashMap<>();
        full.put("IDENTITY_SSO_SERVER_URL", ISSUER);
        full.put("IDENTITY_SSO_LOGIN_CLIENT_ID", "web-login");
        full.put("IDENTITY_SSO_TOKEN_AUDIENCE", "company-api");
        List<String> names = new ArrayList<>(full.keySet());
        for (int mask = 1; mask < 7; mask++) {
            Map<String, String> partial = new LinkedHashMap<>();
            for (int index = 0; index < names.size(); index++) {
                String name = names.get(index);
                partial.put(name, (mask & (1 << index)) != 0 ? full.get(name) : "   ");
            }
            Map<String, String> values = new HashMap<>(partial);
            values.put("IDENTITY_FEDERATION_OIDC_ISSUER", "");
            Settings settings = settings(values);

            // When / Then
            assertThat(settings.federationOidcEnabled()).isTrue();
            assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Enterprise SSO requires all three")
                    .satisfies(error -> {
                        for (Map.Entry<String, String> entry : partial.entrySet()) {
                            assertThat(error.getMessage().contains(entry.getKey()))
                                    .isEqualTo(entry.getValue().isBlank());
                        }
                    });
        }
    }

    @Test
    void loadOidcConnections_blankSsoSettings_keepLocalLoginConfiguration() {
        // Given
        Settings settings = settings(Map.of(
                "IDENTITY_SSO_SERVER_URL", "   ",
                "IDENTITY_SSO_LOGIN_CLIENT_ID", "",
                "IDENTITY_SSO_TOKEN_AUDIENCE", "   ",
                "IDENTITY_FEDERATION_OIDC_ISSUER", ""));

        // When / Then
        assertThat(settings.federationOidcEnabled()).isFalse();
        assertThat(Connections.loadOidcConnections(settings)).isEmpty();
    }

    @Test
    void loadOidcConnections_missingFile_raisesIoError() {
        // Given
        Settings settings = settings(Map.of(
                "IDENTITY_FEDERATION_CONFIG_FILE", tmp.resolve("missing.json").toString()));

        // When / Then
        assertThatThrownBy(() -> Connections.loadOidcConnections(settings))
                .isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void loadOidcConnections_shippedExampleFile_loadsBrowserPkceConnection() {
        // Given: federation.example.json sits in the module directory like identity_center/federation.example.json.
        Path example = Path.of("federation.example.json").toAbsolutePath();
        assertThat(example).exists();
        Settings settings = settings(Map.of("IDENTITY_FEDERATION_CONFIG_FILE", example.toString()));

        // When
        List<OidcConnectionConfig> loaded = Connections.loadOidcConnections(settings);

        // Then
        assertThat(loaded).hasSize(1);
        OidcConnectionConfig options = loaded.get(0);
        assertThat(options.connectionId()).isEqualTo("keycloak");
        assertThat(options.name()).isEqualTo("Enterprise SSO");
        assertThat(options.flow()).isEqualTo("browser_pkce");
        assertThat(options.issuer()).isEqualTo(ISSUER);
        assertThat(options.clientId()).isEqualTo("public-web-client");
        assertThat(options.organizationId()).isEqualTo("federated-keycloak");
        assertThat(options.accessTokenAudience()).isEqualTo("egress_gateway");
        assertThat(options.claimMapping()).containsEntry("preferred_username", "preferred_username");
        assertThat(options.clientSecret()).isNull();
    }

    @Test
    void configuredFederations_fileConnectionAndDemo_buildsRegistrationsInOrder() {
        // Given
        Path path = tmp.resolve("connections.json");
        writeConnections(path, List.of(customer()));
        Settings settings = settings(Map.of(
                "IDENTITY_FEDERATION_CONFIG_FILE", path.toString(),
                "IDENTITY_FEDERATION_DEMO_ENABLED", "true",
                "IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", "/idp/",
                "IDENTITY_FEDERATION_DEMO_ADMIN_GROUP", "  verified-admins  "));
        SQLiteHandler handler = handler();
        try {
            // When
            List<ConfiguredFederation> registrations = Connections.configuredFederations(settings, handler);

            // Then
            assertThat(registrations).hasSize(2);
            ConfiguredFederation oidc = registrations.get(0);
            assertThat(oidc.connection().connectionId()).isEqualTo("customer-one");
            assertThat(oidc.connection().issuer()).isEqualTo(ISSUER);
            assertThat(oidc.connection().organizationId()).isEqualTo("customer-one-org");
            assertThat(oidc.connection().organizationName()).isEqualTo(oidc.options().name());
            assertThat(oidc.connection().defaultRole()).isEqualTo("member");
            assertThat(oidc.providerType()).isEqualTo("oidc");
            assertThat(oidc.flow()).isEqualTo("browser_pkce");
            assertThat(oidc.provider()).isNull();
            assertThat(oidc.verifier()).isNotNull();
            assertThat(oidc.roleMappings()).isEmpty();

            ConfiguredFederation demo = registrations.get(1);
            assertThat(demo.connection()).isEqualTo(new FederationConnection(
                    "enterprise-demo", "https://idp.enterprise-demo.example", "federated-enterprise-demo",
                    "Enterprise Demo SSO", "member"));
            assertThat(demo.providerType()).isEqualTo("demo");
            assertThat(demo.provider()).isInstanceOf(DemoFederationProvider.class);
            assertThat(demo.verifier()).isNull();
            assertThat(demo.options()).isNull();
            assertThat(demo.flow()).isEqualTo("server_code");
            assertThat(demo.roleMappings())
                    .containsExactly(new FederationRoleMapping("groups", "verified-admins", "admin"));
            assertThat(demo.provider().beginLogin(demo.connection(), "req"))
                    .startsWith("/idp/v1/auth/federation/demo/idp/login?");
            oidc.verifier().close();
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void configuredFederations_blankAdminGroupAndNoOidc_registersDemoWithoutRoleMappings() {
        // Given
        Settings settings = settings(Map.of(
                "IDENTITY_FEDERATION_OIDC_ISSUER", "",
                "IDENTITY_FEDERATION_DEMO_ENABLED", "true",
                "IDENTITY_FEDERATION_DEMO_ADMIN_GROUP", "   "));
        SQLiteHandler handler = handler();
        try {
            // When
            List<ConfiguredFederation> registrations = Connections.configuredFederations(settings, handler);

            // Then
            assertThat(registrations).singleElement().satisfies(item -> {
                assertThat(item.connection().connectionId()).isEqualTo("enterprise-demo");
                assertThat(item.roleMappings()).isEmpty();
            });
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void configuredFederations_nothingEnabled_returnsEmpty() {
        // Given
        Settings settings = settings(Map.of("IDENTITY_FEDERATION_OIDC_ISSUER", ""));
        SQLiteHandler handler = handler();
        try {
            // When / Then
            assertThat(Connections.configuredFederations(settings, handler)).isEmpty();
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void configuredFederations_invalidDemoPrefix_raisesValueError() {
        // Given
        Settings settings = settings(Map.of(
                "IDENTITY_FEDERATION_OIDC_ISSUER", "",
                "IDENTITY_FEDERATION_DEMO_ENABLED", "true",
                "IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", "https://evil.example/idp"));
        SQLiteHandler handler = handler();
        try {
            // When / Then
            assertThatThrownBy(() -> Connections.configuredFederations(settings, handler))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("federation public path prefix must be a relative URL path");
        } finally {
            handler.disconnect();
        }
    }

    private SQLiteHandler handler() {
        SQLiteHandler handler = new SQLiteHandler(tmp.resolve("identity.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit().initAllTables(handler);
        return handler;
    }
}
