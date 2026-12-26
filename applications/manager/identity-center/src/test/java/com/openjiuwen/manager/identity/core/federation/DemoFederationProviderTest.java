/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationError;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Behaviour of identity_center/core/federation/provider.py (exercised in Python through test_federation_store.py
 * and the federation HTTP system test).
 */
class DemoFederationProviderTest {

    private static final FederationConnection CONNECTION = new FederationConnection(
            "enterprise-demo", "https://idp.enterprise-demo.example", "federated-enterprise-demo",
            "Enterprise Demo SSO", "member");

    @Test
    void beginLogin_defaultPrefix_returnsUrlencodedDemoLoginPath() {
        // Given
        DemoFederationProvider provider = new DemoFederationProvider();

        // When
        String url = provider.beginLogin(CONNECTION, "a b/c~d*e");

        // Then: urlencode() uses quote_plus, which keeps "~" and encodes "/", "*" and spaces as "+".
        assertThat(url).isEqualTo("/idp/v1/auth/federation/demo/idp/login"
                + "?connection_id=enterprise-demo&authorization_request_id=a+b%2Fc~d%2Ae");
    }

    @Test
    void beginLogin_emptyOrSlashPrefix_returnsRootRelativePath() {
        // Given / When / Then
        assertThat(new DemoFederationProvider("").beginLogin(CONNECTION, "r"))
                .startsWith("/v1/auth/federation/demo/idp/login?");
        assertThat(new DemoFederationProvider(" / ").beginLogin(CONNECTION, "r"))
                .startsWith("/v1/auth/federation/demo/idp/login?");
        assertThat(new DemoFederationProvider(" /portal/idp// ").beginLogin(CONNECTION, "r"))
                .startsWith("/portal/idp/v1/auth/federation/demo/idp/login?");
    }

    @ParameterizedTest
    @ValueSource(strings = {"idp", "//evil.example/idp", "https://evil.example/idp"})
    void constructor_nonRelativePrefix_raisesValueError(String prefix) {
        // Given / When / Then
        assertThatThrownBy(() -> new DemoFederationProvider(prefix))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("federation public path prefix must be a relative URL path");
    }

    @Test
    void consumeCallback_completeParameters_returnsNormalizedIdentity() {
        // Given
        Map<String, String> parameters = new HashMap<>();
        parameters.put("authorization_request_id", " req-1 ");
        parameters.put("employee_id", " employee-1 ");
        parameters.put("display_name", "\u00a0Alice\u00a0");
        parameters.put("email", " alice@example.test ");
        parameters.put("groups", "employees, ,enterprise-admins ,");
        parameters.put("is_admin", "true");

        // When
        FederationAuthenticationResult result =
                new DemoFederationProvider().consumeCallback(CONNECTION, parameters);

        // Then
        assertThat(result.authorizationRequestId()).isEqualTo("req-1");
        ExternalIdentity identity = result.identity();
        assertThat(identity.connectionId()).isEqualTo("enterprise-demo");
        assertThat(identity.issuer()).isEqualTo("https://idp.enterprise-demo.example");
        assertThat(identity.externalSubject()).isEqualTo("employee-1");
        assertThat(identity.displayName()).isEqualTo("Alice");
        assertThat(identity.email()).isEqualTo("alice@example.test");
        assertThat(identity.attributes()).containsOnlyKeys("employee_id", "email", "groups");
        assertThat(identity.attributes().get("employee_id")).isEqualTo("employee-1");
        assertThat(identity.attributes().get("email")).isEqualTo("alice@example.test");
        assertThat(identity.attributes().get("groups")).isEqualTo(List.of("employees", "enterprise-admins"));
    }

    @Test
    void consumeCallback_blankEmailAndNoGroups_keepsNullEmailAttribute() {
        // Given
        Map<String, String> parameters = Map.of(
                "authorization_request_id", "req-1", "employee_id", "e", "display_name", "E", "email", "  ");

        // When
        ExternalIdentity identity = new DemoFederationProvider().consumeCallback(CONNECTION, parameters).identity();

        // Then
        assertThat(identity.email()).isNull();
        assertThat(identity.attributes()).containsEntry("email", null);
        assertThat(identity.attributes().get("groups")).isEqualTo(List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"authorization_request_id", "employee_id", "display_name"})
    void consumeCallback_missingRequiredParameter_raisesFederationError(String missing) {
        // Given
        Map<String, String> parameters = new HashMap<>(Map.of(
                "authorization_request_id", "req-1", "employee_id", "e", "display_name", "E"));
        parameters.put(missing, "   ");

        // When / Then
        assertThatThrownBy(() -> new DemoFederationProvider().consumeCallback(CONNECTION, parameters))
                .isInstanceOf(FederationError.class)
                .hasMessage("authorization_request_id, employee_id and display_name are required");
    }
}
