/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/**
 * Startup smoke test of the identity service (port of the {@code identity_center/app.py} lifespan).
 *
 * <p>Starts the full Spring context against a temporary SQLite identity database, the way the Python service runs
 * by default, and checks the wiring end to end: tables created, admin seeded, password login, an admin-only IAM
 * listing (directory eligibility answered by a local stand-in for the manager authorization endpoint) and the
 * RS256 public key endpoint.
 *
 * @since 2026-12-18
 */
@SpringBootTest
@AutoConfigureMockMvc
class IdentityCenterApplicationTest {
    private static final String ADMIN_PASSWORD = "Adm1n-Smoke-Pass!";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Path tempDir;

    private static HttpServer authzServer;

    @Autowired
    private MockMvc mvc;

    @DynamicPropertySource
    static void identityProperties(DynamicPropertyRegistry registry) throws IOException {
        tempDir = Files.createTempDirectory("identity-center-test");
        authzServer = startAuthzServer();
        registry.add("IDENTITY_SQLITE_PATH", () -> tempDir.resolve("identity.db").toString());
        registry.add("IDENTITY_ADMIN_PASSWORD", () -> ADMIN_PASSWORD);
        registry.add("IDENTITY_SEED_USER1", () -> "false");
        registry.add("MANAGER_WEB_PROXY_TARGET",
                () -> "http://127.0.0.1:" + authzServer.getAddress().getPort());
    }

    @AfterAll
    static void stopAuthzServer() {
        if (authzServer != null) {
            authzServer.stop(0);
        }
    }

    @Test
    void startup_defaultSqlite_adminCanLoginAndListUsers() throws Exception {
        // Given: the application context started against a fresh SQLite identity database
        // When: the seeded admin logs in with the password flow
        MvcResult login = mvc.perform(post("/v1/auth/token")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("username", "admin")
                        .param("password", ADMIN_PASSWORD))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode token = JSON.readTree(login.getResponse().getContentAsString());
        String accessToken = token.path("access_token").asText();

        // Then: the token authorizes the admin-only IAM listing and the public key is served
        assertThat(accessToken).isNotBlank();
        assertThat(token.path("token_type").asText()).isEqualToIgnoringCase("bearer");
        mvc.perform(get("/v1/users/").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].user_id").value("admin"))
                .andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/v1/orgs/").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk());
        MvcResult publicKey = mvc.perform(get("/v1/auth/public_key"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(publicKey.getResponse().getContentAsString()).contains("BEGIN PUBLIC KEY");
    }

    @Test
    void usersList_withoutToken_returns401() throws Exception {
        // Given: the started application
        // When: the IAM listing is called without a bearer token
        // Then: FastAPI's OAuth2PasswordBearer answer is reproduced
        mvc.perform(get("/v1/users/"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Not authenticated"));
    }

    /**
     * Local stand-in for the manager {@code GET /api/v1/authz/me} endpoint: the admin is a platform admin.
     */
    private static HttpServer startAuthzServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/authz/me", exchange -> {
                byte[] body = "{\"code\":200,\"data\":{\"user_id\":\"admin\",\"is_platform_admin\":true}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot start the authorization stand-in", exc);
        }
    }
}
