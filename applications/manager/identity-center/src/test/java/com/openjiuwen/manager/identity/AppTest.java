/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Tests for {@link App} (port of identity_center/app.py {@code create_app}): the routes registered under
 * {@code /v1}, the CORS middleware in front of every path and the FastAPI/Starlette router answers (404, 405 with
 * {@code Allow}, 307 {@code redirect_slashes}). Runs the full context on a temporary SQLite database.
 *
 * @since 2026-12-18
 */
@SpringBootTest
@AutoConfigureMockMvc
class AppTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private App app;

    @DynamicPropertySource
    static void identityProperties(DynamicPropertyRegistry registry) throws IOException {
        Path dir = Files.createTempDirectory("identity-app-test");
        registry.add("IDENTITY_SQLITE_PATH", () -> dir.resolve("identity.db").toString());
        registry.add("IDENTITY_ADMIN_PASSWORD", () -> "App-Test-Pass1");
        registry.add("IDENTITY_SEED_USER1", () -> "false");
    }

    @Test
    void lifespan_started_exposesStateObjects() {
        // Given / When: the context started
        // Then: app.state equivalents are available
        assertThat(app.isRunning()).isTrue();
        assertThat(app.federationService()).isPresent();
        assertThat(app.directoryAuthorizer()).isNotNull();
        assertThat(app.dbHandler()).isNotNull();
    }

    @Test
    void publicKey_registeredUnderV1Auth_isServed() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/v1/auth/public_key"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Vary")).contains("Origin");
    }

    @Test
    void unknownPath_is404JsonDetail() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/nope"));

        // Then
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("{\"detail\":\"Not Found\"}");
    }

    @Test
    void wrongMethod_is405WithAllow() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(delete("/v1/auth/public_key"));

        // Then
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).isEqualTo("GET");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"detail\":\"Method Not Allowed\"}");
    }

    @Test
    void head_onGetRoute_is405LikeFastApi() throws Exception {
        // Given: FastAPI routes never add HEAD
        // When
        MockHttpServletResponse response = perform(head("/v1/auth/public_key"));

        // Then
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).isEqualTo("GET");
    }

    @Test
    void plainOptions_onRoute_is405() throws Exception {
        // Given: an OPTIONS request that is not a CORS preflight
        // When
        MockHttpServletResponse response = perform(options("/v1/auth/public_key"));

        // Then
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"detail\":\"Method Not Allowed\"}");
    }

    @Test
    void preflight_unknownPath_isAnsweredByCors() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(options("/does/not/exist").header("Origin", "http://web.test")
                .header("Access-Control-Request-Method", "POST"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://web.test");
    }

    @Test
    void trailingSlash_onRoute_redirects307() throws Exception {
        // Given: /v1/auth/public_key is a route, /v1/auth/public_key/ is not
        // When
        MockHttpServletResponse response = perform(get("/v1/auth/public_key/").queryParam("a", "1")
                .header("Host", "identity.test:8770"));

        // Then: Starlette redirect_slashes
        assertThat(response.getStatus()).isEqualTo(307);
        assertThat(response.getHeader("Location")).isEqualTo("http://identity.test:8770/v1/auth/public_key?a=1");
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    void missingTrailingSlash_onRoute_redirects307() throws Exception {
        // Given: /v1/auth/token/ is not a route but its twin without the slash is
        // When
        MockHttpServletResponse response = perform(post("/v1/auth/token/"));

        // Then
        assertThat(response.getStatus()).isEqualTo(307);
        assertThat(response.getHeader("Location")).isEqualTo("http://localhost/v1/auth/token");
    }

    @Test
    void wrongMethod_severalRoutesOnPath_allowNamesFirstRegisteredRoute() throws Exception {
        // Given: GET, PATCH and DELETE are registered on /v1/users/{user_id}, GET first
        // When
        MockHttpServletResponse response = perform(post("/v1/users/admin"));

        // Then: Starlette answers with the first partial match only
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).isEqualTo("GET");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"detail\":\"Method Not Allowed\"}");
    }

    @Test
    void wrongMethod_literalRouteBeforeParameterRoute_allowNamesLiteralRoute() throws Exception {
        // Given: POST /v1/users/batch is registered before GET /v1/users/{user_id}
        // When
        MockHttpServletResponse response = perform(put("/v1/users/batch"));

        // Then
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).isEqualTo("POST");
    }

    @Test
    void head_onParameterRoute_is405WithFirstRoute() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(head("/v1/orgs/g1"));

        // Then
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).isEqualTo("GET");
    }

    @Test
    void collectionWithoutTrailingSlash_redirects307BeforeAuthentication() throws Exception {
        // Given: the Python routes are /v1/orgs/ and /v1/users/; /v1/orgs is not a route
        // When
        MockHttpServletResponse list = perform(get("/v1/orgs").queryParam("page", "2"));
        MockHttpServletResponse wrongMethod = perform(delete("/v1/users"));

        // Then: redirect_slashes, without running the admin dependency
        assertThat(list.getStatus()).isEqualTo(307);
        assertThat(list.getHeader("Location")).isEqualTo("http://localhost/v1/orgs/?page=2");
        assertThat(wrongMethod.getStatus()).isEqualTo(307);
        assertThat(wrongMethod.getHeader("Location")).isEqualTo("http://localhost/v1/users/");
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }
}
