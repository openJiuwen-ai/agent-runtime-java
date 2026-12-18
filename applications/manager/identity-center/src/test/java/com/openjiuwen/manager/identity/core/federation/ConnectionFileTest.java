/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig.InvalidConfig;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Behaviour of identity_center/core/federation/connections.py {@code ConnectionFile.model_validate_json}
 * ({@code extra="forbid"}, {@code hide_input_in_errors=True}); expectations follow Pydantic v2 error types and the
 * order in which Pydantic reports them (declared fields first, forbidden extras last).
 */
class ConnectionFileTest {

    private static final String CONNECTION = "{\"connection_id\": \"keycloak\","
            + " \"issuer\": \"https://sso.example.test/realms/customer\", \"client_id\": \"web\","
            + " \"organization_id\": \"federated-keycloak\", \"access_token_audience\": \"egress_gateway\"}";

    @Test
    void modelValidateJson_validDocument_keepsConnectionOrder() {
        // Given
        String json = "{\"connections\": [" + CONNECTION + ", "
                + CONNECTION.replace("\"keycloak\"", "\"second\"") + "]}";

        // When
        ConnectionFile file = ConnectionFile.modelValidateJson(json);

        // Then
        assertThat(file.connections()).extracting(c -> c.connectionId()).containsExactly("keycloak", "second");
    }

    @Test
    void modelValidateJson_emptyList_returnsNoConnections() {
        // Given / When
        ConnectionFile file = ConnectionFile.modelValidateJson("{\"connections\": []}");

        // Then
        assertThat(file.connections()).isEmpty();
    }

    @Test
    void modelValidateJson_extraTopLevelKey_raisesExtraForbidden() {
        // Given / When / Then
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson("{\"connections\": [], \"version\": 1}"))
                .isInstanceOfSatisfying(InvalidConfig.class, error -> {
                    assertThat(error.location()).contains("version");
                    assertThat(error.getMessage()).isEqualTo("1 validation error for ConnectionFile\nversion\n"
                            + "  Extra inputs are not permitted [type=extra_forbidden]");
                });
    }

    @Test
    void modelValidateJson_missingConnectionsWithExtraKey_reportsMissingFieldFirst() {
        // Given / When / Then
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson("{\"connection\": []}"))
                .isInstanceOfSatisfying(InvalidConfig.class, error -> {
                    assertThat(error.location()).contains("connections");
                    assertThat(error.getMessage()).contains("Field required [type=missing]");
                });
    }

    @Test
    void modelValidateJson_connectionsNotAList_raisesListType() {
        // Given / When / Then
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson("{\"connections\": {}}"))
                .isInstanceOfSatisfying(InvalidConfig.class, error ->
                        assertThat(error.getMessage()).contains("Input should be a valid list [type=list_type]"));
    }

    @Test
    void modelValidateJson_topLevelArray_raisesModelType() {
        // Given / When / Then
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson("[]"))
                .isInstanceOfSatisfying(InvalidConfig.class, error ->
                        assertThat(error.getMessage()).isEqualTo("1 validation error for ConnectionFile\n"
                                + "  Input should be an object [type=model_type]"));
    }

    @Test
    void modelValidateJson_malformedJson_raisesJsonInvalid() {
        // Given / When / Then
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson("{\"connections\": [}"))
                .isInstanceOf(InvalidConfig.class)
                .hasMessageContaining("[type=json_invalid]");
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson("{\"connections\": []} trailing"))
                .isInstanceOf(InvalidConfig.class)
                .hasMessageContaining("[type=json_invalid]");
    }

    @Test
    void modelValidateJson_invalidConnection_reportsNestedLocationWithoutInput() {
        // Given
        String json = "{\"connections\": [" + CONNECTION.replace("\"client_id\": \"web\",", "") + "]}";

        // When / Then
        assertThatThrownBy(() -> ConnectionFile.modelValidateJson(json))
                .isInstanceOfSatisfying(InvalidConfig.class, error -> {
                    assertThat(error.location()).contains("connections.0.client_id");
                    assertThat(error.getMessage()).startsWith("1 validation error for ConnectionFile\n"
                            + "connections.0.client_id\n");
                });
    }

    @Test
    void modelValidateJson_shippedExample_isValid() throws IOException {
        // Given
        String json = Files.readString(Path.of("federation.example.json"), StandardCharsets.UTF_8);

        // When
        ConnectionFile file = ConnectionFile.modelValidateJson(json);

        // Then
        assertThat(file.connections()).singleElement()
                .satisfies(c -> assertThat(c.flow()).isEqualTo("browser_pkce"));
    }
}
