/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.JacksonConfig;

/**
 * Tests for the response models of identity_center/schemas (auth_schemas.py {@code TokenResponse},
 * {@code UserOut}; federation_schemas.py {@code FederatedTokenResponse}, {@code FederationAccessToken},
 * {@code FederationConnectionOut}, {@code FederationConnectionsOut}, {@code FederationBrowserConfiguration}):
 * wire names, defaults and {@code None} handling as FastAPI serialises them.
 *
 * @since 2026-12-18
 */
class TokenResponseTest {
    private ObjectMapper json;

    @BeforeEach
    void setUp() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().identityJacksonCustomizer().customize(builder);
        json = builder.build();
    }

    @Test
    void tokenResponse_defaultType_isLowercaseBearer() throws Exception {
        // Given / When
        TokenResponse token = new TokenResponse("a", 1800, "r");

        // Then
        assertThat(json.writeValueAsString(token))
                .isEqualTo("{\"access_token\":\"a\",\"token_type\":\"bearer\",\"expires_in\":1800,"
                        + "\"refresh_token\":\"r\"}");
        assertThat(new TokenResponse("a", null, 1, "r").tokenType()).isEqualTo("bearer");
    }

    @Test
    void federatedTokenResponse_withoutFederation_keepsNullFields() throws Exception {
        // Given / When
        FederatedTokenResponse token = new FederatedTokenResponse("a", null, 60, "r", null, null);

        // Then: response_model serialisation keeps None values
        assertThat(json.writeValueAsString(token))
                .isEqualTo("{\"access_token\":\"a\",\"token_type\":\"bearer\",\"expires_in\":60,"
                        + "\"refresh_token\":\"r\",\"federation\":null,\"federation_expires_at\":null}");
    }

    @Test
    void federatedTokenResponse_withFederation_nestsAccessToken() throws Exception {
        // Given
        FederationAccessToken upstream = new FederationAccessToken("kc", "u1", "secret-token");

        // When
        String text = json.writeValueAsString(new FederatedTokenResponse("a", "bearer", 60, "r", upstream, 99L));

        // Then
        assertThat(text).endsWith("\"federation\":{\"connection_id\":\"kc\",\"user_id\":\"u1\","
                + "\"access_token\":\"secret-token\",\"token_type\":\"Bearer\"},\"federation_expires_at\":99}");
    }

    @Test
    void federationAccessToken_toString_hidesToken() {
        // Given / When / Then: Field(repr=False)
        assertThat(new FederationAccessToken("kc", "u1", "secret-token").toString())
                .doesNotContain("secret-token").contains("kc");
    }

    @Test
    void userOut_defaults_areFalseAndEmptyGroups() throws Exception {
        // Given / When
        UserOut user = new UserOut("u1", null, false, null, null);

        // Then
        assertThat(json.writeValueAsString(user)).isEqualTo("{\"user_id\":\"u1\",\"display_name\":null,"
                + "\"is_admin\":false,\"status\":null,\"groups\":[]}");
    }

    @Test
    void federationConnections_defaultFlow_isServerCode() throws Exception {
        // Given
        FederationConnectionsOut out = new FederationConnectionsOut(
                List.of(new FederationConnectionOut("kc", "Keycloak"), new FederationConnectionOut("b", "B", null)));

        // When / Then
        assertThat(json.writeValueAsString(out)).isEqualTo("{\"connections\":["
                + "{\"connection_id\":\"kc\",\"name\":\"Keycloak\",\"flow\":\"server_code\"},"
                + "{\"connection_id\":\"b\",\"name\":\"B\",\"flow\":\"server_code\"}]}");
    }

    @Test
    void browserConfiguration_wireNames_areSnakeCase() throws Exception {
        // Given
        FederationBrowserConfiguration config =
                new FederationBrowserConfiguration("kc", "browser_pkce", "https://idp", "web", "openid", true);

        // When / Then
        assertThat(json.writeValueAsString(config)).isEqualTo("{\"connection_id\":\"kc\",\"flow\":\"browser_pkce\","
                + "\"authority\":\"https://idp\",\"client_id\":\"web\",\"scope\":\"openid\","
                + "\"automatic_silent_renew\":true}");
    }
}
