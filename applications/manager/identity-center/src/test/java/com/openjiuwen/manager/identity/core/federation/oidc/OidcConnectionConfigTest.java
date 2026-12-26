/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.manager.identity.infrastructure.Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of the {@code OidcConnectionConfig} cases of identity_center/tests/unit_tests/test_oidc_federation.py
 * (surface normalization, redirect URIs per surface, silent renew, SSO and legacy environment settings).
 *
 * @since 2026-12-18
 */
class OidcConnectionConfigTest {
    private static final String ISSUER = "https://sso.example.test/realms/customer";
    private static final String CALLBACK = "https://app.example.test/idp/v1/auth/federation/keycloak/callback";

    /** Python {@code _settings(**overrides)}; a {@code null} override leaves the variable unset. */
    static Settings settings(Map<String, String> overrides) {
        Map<String, String> values = new HashMap<>();
        values.put("IDENTITY_FEDERATION_DEMO_ENABLED", "false");
        values.put("IDENTITY_FEDERATION_OIDC_ISSUER", ISSUER);
        values.put("IDENTITY_FEDERATION_OIDC_CLIENT_ID", "identity-center");
        values.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", "unit-test-client-secret");
        values.put("IDENTITY_FEDERATION_OIDC_REDIRECT_URI", CALLBACK);
        values.put("IDENTITY_SEED_ADMIN", "false");
        values.put("IDENTITY_SEED_USER1", "false");
        values.putAll(overrides);
        values.values().removeIf(value -> value == null);
        return Settings.of(values);
    }

    private static OidcConnectionConfig copy(OidcConnectionConfig o, String surface, Object redirectUri) {
        return new OidcConnectionConfig(o.connectionId(), o.name(), o.flow(), surface, o.issuer(), o.clientId(),
                o.clientSecret(), redirectUri, o.organizationId(), o.accessTokenAudience(), o.scope(),
                o.caBundle(), o.handoffAccessToken(), o.automaticSilentRenew(), o.requireExp(), o.claimMapping());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "user|user",
        "' manager '|manager",
        "manager,user|manager,user",
        "' user, manager '|manager,user",
        "'manager, user,manager'|manager,user"})
    void constructor_surfaceList_isNormalized(String value, String expected) {
        // Given the legacy environment connection
        OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings(Map.of()));
        assertThat(options.surface()).isEqualTo("user");

        // When the surface is replaced / Then it is normalized
        assertThat(copy(options, value, options.redirectUri()).surface()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "user,", "user,,manager", "manager,other"})
    void constructor_invalidSurface_rejected(String value) {
        // Given the legacy environment connection
        OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings(Map.of()));

        // When / Then
        assertThatThrownBy(() -> copy(options, value, options.redirectUri()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("surface");
    }

    @Test
    void fromJson_nonStringSurface_rejected() {
        // Given connection objects whose surface is a list or null
        for (String surface : List.of("[\"user\"]", "null")) {
            JsonNode node = parse("{\"connection_id\": \"keycloak\", \"issuer\": \"" + ISSUER + "\", "
                    + "\"client_id\": \"portal\", \"organization_id\": \"users\", "
                    + "\"access_token_audience\": \"tools\", \"surface\": " + surface + "}");

            // When / Then
            assertThatThrownBy(() -> OidcConnectionConfig.fromJson(node))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("surface");
        }
    }

    @Test
    void constructor_serverCallbacks_mustMatchConfiguredSurfaces() {
        // Given the legacy server-code connection
        OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings(Map.of()));

        // When / Then: a per-surface mapping must name exactly the allowed surfaces
        assertThatThrownBy(() -> copy(options, "manager,user", Map.of("user", CALLBACK)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("redirect_uri");
        assertThatThrownBy(() -> copy(options, null, Map.of("user", CALLBACK)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("redirect_uri");
        Map<String, String> both = new LinkedHashMap<>();
        both.put("user", CALLBACK);
        both.put("manager", CALLBACK.replace("app.", "manager."));
        assertThat(copy(options, null, both).callbackUris()).hasSize(2);
    }

    @Test
    void fromJson_silentRenew_defaultsToTrueAndCanBeDisabled() {
        // Given / When
        String base = "\"connection_id\": \"keycloak\", \"issuer\": \"" + ISSUER + "\", \"client_id\": \"portal\", "
                + "\"organization_id\": \"users\", \"access_token_audience\": \"tools\"";
        OidcConnectionConfig defaults = OidcConnectionConfig.fromJson(parse("{" + base + "}"));
        OidcConnectionConfig disabled = OidcConnectionConfig.fromJson(
                parse("{" + base + ", \"automatic_silent_renew\": false}"));

        // Then
        assertThat(defaults.automaticSilentRenew()).isTrue();
        assertThat(disabled.automaticSilentRenew()).isFalse();
        assertThat(defaults.flow()).isEqualTo("browser_pkce");
        assertThat(defaults.clientSecret()).isNull();
    }

    @Test
    void fromSettings_legacyFlow_keepsSecretRequirement() {
        // Given the legacy environment defaults
        OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings(Map.of()));

        // Then server_code is used without the exp requirement
        assertThat(options.flow()).isEqualTo("server_code");
        assertThat(options.requireExp()).isFalse();

        // When the secret is missing / Then the connection is rejected
        Map<String, String> noSecret = new HashMap<>();
        noSecret.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        assertThatThrownBy(() -> OidcConnectionConfig.fromSettings(settings(noSecret)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("server_code requires");
    }

    @Test
    void fromSettings_legacyBrowserFlow_requiresExpWithoutSecret() {
        // Given the legacy environment in browser mode without a secret or redirect URI
        Map<String, String> overrides = new HashMap<>();
        overrides.put("IDENTITY_FEDERATION_OIDC_FLOW", "browser_pkce");
        overrides.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        overrides.put("IDENTITY_FEDERATION_OIDC_REDIRECT_URI", "");

        // When
        OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings(overrides));

        // Then
        assertThat(options.flow()).isEqualTo("browser_pkce");
        assertThat(options.requireExp()).isTrue();
        assertThat(options.issuer()).isEqualTo(ISSUER);
    }

    @Test
    void fromSettings_ssoAddress_enablesBrowserLoginWithExplicitAudience() {
        // Given the three SSO settings next to old backend credentials
        Settings settings = settings(Map.of(
                "IDENTITY_SSO_SERVER_URL", ISSUER,
                "IDENTITY_SSO_LOGIN_CLIENT_ID", "web-login",
                "IDENTITY_SSO_TOKEN_AUDIENCE", "company-api",
                "IDENTITY_FEDERATION_OIDC_ISSUER", ""));

        // When
        OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings);

        // Then the SSO values win and the old secret is never used
        assertThat(settings.federationOidcEnabled()).isTrue();
        assertThat(options.clientId()).isEqualTo("web-login");
        assertThat(options.accessTokenAudience()).isEqualTo("company-api");
        assertThat(options.requireExp()).isTrue();
        assertThat(options.flow()).isEqualTo("browser_pkce");
        assertThat(options.clientSecret()).isNull();
        assertThat(options.redirectUri()).isEqualTo("");
        assertThat(settings(Map.of("IDENTITY_FEDERATION_OIDC_ISSUER", "")).federationOidcEnabled()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<unset>", "", "   "})
    void fromSettings_ssoWithoutAudience_namesMissingVariable(String audience) {
        // Given SSO settings without a token audience
        Map<String, String> values = new HashMap<>();
        values.put("IDENTITY_SSO_SERVER_URL", ISSUER);
        values.put("IDENTITY_SSO_LOGIN_CLIENT_ID", "web-login");
        if (!"<unset>".equals(audience)) {
            values.put("IDENTITY_SSO_TOKEN_AUDIENCE", audience);
        }
        Settings settings = settings(values);
        assertThat(settings.ssoTokenAudience()).isEqualTo("<unset>".equals(audience) ? "" : audience);

        // When / Then
        assertThatThrownBy(() -> OidcConnectionConfig.fromSettings(settings))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("IDENTITY_SSO_TOKEN_AUDIENCE");
    }

    @Test
    void fromSettings_ssoWithoutClientId_namesMissingVariable() {
        // Given / When / Then
        Settings settings = settings(Map.of("IDENTITY_SSO_SERVER_URL", ISSUER,
                "IDENTITY_SSO_TOKEN_AUDIENCE", "company-api"));
        assertThatThrownBy(() -> OidcConnectionConfig.fromSettings(settings))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("IDENTITY_SSO_LOGIN_CLIENT_ID");
    }

    @Test
    void fromSettings_partialSso_namesExactlyTheMissingVariables() {
        List<String> names = List.of(
                "IDENTITY_SSO_SERVER_URL", "IDENTITY_SSO_LOGIN_CLIENT_ID", "IDENTITY_SSO_TOKEN_AUDIENCE");
        List<String> values = List.of(ISSUER, "web-login", "company-api");
        for (int mask = 1; mask < 7; mask++) {
            // Given a partial set of SSO settings (missing ones are blank)
            Map<String, String> partial = new LinkedHashMap<>();
            for (int index = 0; index < names.size(); index++) {
                partial.put(names.get(index), (mask & (1 << index)) != 0 ? values.get(index) : "   ");
            }
            Map<String, String> overrides = new HashMap<>(partial);
            overrides.put("IDENTITY_FEDERATION_OIDC_ISSUER", "");
            Settings settings = settings(overrides);
            assertThat(settings.federationOidcEnabled()).isTrue();

            // When
            Throwable error = catchThrowable(
                    () -> OidcConnectionConfig.fromSettings(settings));

            // Then
            assertThat(error).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Enterprise SSO requires all three");
            for (Map.Entry<String, String> entry : partial.entrySet()) {
                assertThat(error.getMessage().contains(entry.getKey())).isEqualTo(entry.getValue().isBlank());
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"<unset>|user", "''|user", "user|user", "manager|manager"})
    void fromSettings_environmentSurface_appliesToEveryFlow(String configured, String expected) {
        // Given each environment flavour with the configured surface
        List<Map<String, String>> flavours = List.of(
                Map.of(),
                Map.of("IDENTITY_FEDERATION_OIDC_FLOW", "browser_pkce"),
                Map.of("IDENTITY_SSO_SERVER_URL", ISSUER, "IDENTITY_SSO_LOGIN_CLIENT_ID", "identity-center",
                        "IDENTITY_SSO_TOKEN_AUDIENCE", "egress_gateway"));
        for (Map<String, String> flavour : flavours) {
            Map<String, String> overrides = new HashMap<>(flavour);
            if (flavour.containsKey("IDENTITY_FEDERATION_OIDC_FLOW")) {
                overrides.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
            }
            if (!"<unset>".equals(configured)) {
                overrides.put("IDENTITY_FEDERATION_OIDC_SURFACE", configured);
            }

            // When
            OidcConnectionConfig options = OidcConnectionConfig.fromSettings(settings(overrides));

            // Then the connection serves exactly that surface
            assertThat(options.allowedSurfaces()).containsExactly(expected);
        }
    }

    @Test
    void fromJson_pythonWhitespace_isStrippedAndSplitLikeStrMethods() {
        // Given a browser connection whose issuer, surface and scope use non-ASCII Python whitespace
        JsonNode node = parse("{\"connection_id\": \"keycloak\", \"issuer\": \"\\u00a0" + ISSUER + "/\\u00a0\","
                + " \"client_id\": \"identity-center\", \"organization_id\": \"customer\","
                + " \"access_token_audience\": \"egress_gateway\", \"surface\": \"\\u00a0user\","
                + " \"scope\": \"openid\\u3000email\"}");

        // When
        OidcConnectionConfig options = OidcConnectionConfig.fromJson(node);

        // Then str.strip() removes the no-break spaces and str.split() finds openid in the scope
        assertThat(options.issuer()).isEqualTo(ISSUER);
        assertThat(options.surface()).isEqualTo("user");
        assertThat(options.scope()).isEqualTo("openid\u3000email");
    }

    @Test
    void toString_clientSecret_isHidden() {
        // Given / When
        String text = OidcConnectionConfig.fromSettings(settings(Map.of())).toString();

        // Then
        assertThat(text).doesNotContain("unit-test-client-secret");
    }

    private static JsonNode parse(String json) {
        try {
            return TestJwts.JSON.readTree(json);
        } catch (JsonProcessingException exc) {
            throw new IllegalStateException(exc);
        }
    }
}
