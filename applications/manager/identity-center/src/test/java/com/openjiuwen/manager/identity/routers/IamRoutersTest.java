/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.core.iam.OrgService;
import com.openjiuwen.manager.identity.core.iam.UserService;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Tests of {@link IamRouters} and {@link IamRoutersAdminGuard}.
 *
 * <p>Port of {@code identity_center/tests/system_tests/test_directory_authorization_http.py}: the full application
 * runs against a temporary SQLite identity database with the seeded {@code admin} and {@code user1}; the manager
 * authorization endpoint ({@code GET /api/v1/authz/me}) is a local stand-in (the Python test uses an
 * {@code httpx.MockTransport}) that decodes the bearer token's subject and answers from a decision table. Further
 * cases pin the router behaviour of {@code iam_routers.py} (400/404 bodies, batch creation, membership endpoints).
 *
 * @since 2026-12-18
 */
@SpringBootTest
@AutoConfigureMockMvc
class IamRoutersTest {
    private static final String PASSWORD = "directory-test-password";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Map<String, Boolean> DECISIONS = new ConcurrentHashMap<>();

    private static final List<String> CALLS = new CopyOnWriteArrayList<>();

    private static final AtomicInteger AUTHZ_STATUS = new AtomicInteger(200);

    private static Path tempDir;

    private static HttpServer authzServer;

    private static final Map<String, JsonNode> BUNDLES = new ConcurrentHashMap<>();

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserService userService;

    @Autowired
    private OrgService orgService;

    @DynamicPropertySource
    static void identityProperties(DynamicPropertyRegistry registry) throws IOException {
        tempDir = Files.createTempDirectory("identity-iam-routers-test");
        authzServer = startAuthzServer();
        registry.add("IDENTITY_DB_TYPE", () -> "sqlite");
        registry.add("IDENTITY_SQLITE_PATH", () -> tempDir.resolve("identity.db").toString());
        registry.add("IDENTITY_FEDERATION_DEMO_ENABLED", () -> "false");
        registry.add("IDENTITY_SEED_ADMIN", () -> "true");
        registry.add("IDENTITY_SEED_USER1", () -> "true");
        registry.add("IDENTITY_ADMIN_PASSWORD", () -> PASSWORD);
        registry.add("IDENTITY_USER1_PASSWORD", () -> PASSWORD);
        registry.add("MANAGER_WEB_PROXY_TARGET",
                () -> "http://127.0.0.1:" + authzServer.getAddress().getPort());
    }

    @AfterAll
    static void stopAuthzServer() {
        if (authzServer != null) {
            authzServer.stop(0);
        }
    }

    /**
     * Mirrors the per-test Python fixture: fresh decisions, call log and status; user1 active; directory records
     * created by earlier tests removed; one token bundle per (user, surface).
     */
    @BeforeEach
    void resetFixture() throws Exception {
        DECISIONS.clear();
        DECISIONS.put("admin", true);
        DECISIONS.put("user1", false);
        AUTHZ_STATUS.set(200);
        userService.update("user1", null, null, "active", null);
        for (String uid : List.of("B", "b1", "b2", "b3")) {
            userService.delete(uid);
        }
        for (String gid : List.of("B", "g1", "g2")) {
            orgService.delete(gid);
        }
        if (BUNDLES.isEmpty()) {
            for (String[] login : new String[][] {{"admin", "manager"}, {"user1", "manager"}, {"user1", "user"}}) {
                MvcResult result = mvc.perform(post("/v1/auth/token")
                                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                .header("X-Jiuwen-Web-Surface", login[1])
                                .param("username", login[0])
                                .param("password", PASSWORD))
                        .andExpect(status().isOk())
                        .andReturn();
                BUNDLES.put(login[0] + "_" + login[1], JSON.readTree(result.getResponse().getContentAsString()));
            }
        }
        CALLS.clear();
    }

    private static String bearer(String key) {
        return "Bearer " + BUNDLES.get(key).path("access_token").asText();
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder builder, String key) {
        return builder.header("Authorization", bearer(key));
    }

    private MockHttpServletRequestBuilder json(HttpMethod method, String path, String key, Object body)
            throws IOException {
        MockHttpServletRequestBuilder builder = as(request(method, path), key);
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(body));
        }
        return builder;
    }

    static Stream<Arguments> directoryWrites() {
        return Stream.of(
                Arguments.of("GET", "/v1/users/", null),
                Arguments.of("POST", "/v1/users/", Map.of("username", "B", "password", "B-password",
                        "display_name", "B")),
                Arguments.of("PATCH", "/v1/users/admin", Map.of("display_name", "B")),
                Arguments.of("DELETE", "/v1/users/admin", null),
                Arguments.of("PUT", "/v1/users/admin/orgs", Map.of("group_ids", List.of())),
                Arguments.of("GET", "/v1/orgs/", null),
                Arguments.of("POST", "/v1/orgs/", Map.of("group_id", "B", "display_name", "B")),
                Arguments.of("PATCH", "/v1/orgs/B", Map.of("display_name", "C")),
                Arguments.of("DELETE", "/v1/orgs/B", null),
                Arguments.of("POST", "/v1/orgs/B/members", Map.of("user_ids", List.of("admin"))));
    }

    @ParameterizedTest
    @MethodSource("directoryWrites")
    void directory_ordinaryManagerSession_returns403(String method, String path, Object body) throws Exception {
        // Given: user1 holds a manager session but is not a platform admin
        // When: any directory endpoint is called
        mvc.perform(json(HttpMethod.valueOf(method), path, "user1_manager", body))
                // Then: 403 "admin required", after exactly one authorization query for user1
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("admin required"));
        assertThat(CALLS).containsExactly("user1");
    }

    @Test
    void directory_ordinarySessionWithInvalidBody_returns403BeforeValidation() throws Exception {
        // Given: user1 (not admin) and a body that fails validation
        // When
        mvc.perform(json(HttpMethod.POST, "/v1/users/", "user1_manager", Map.of("username", "")))
                // Then: the router dependency answers first, as FastAPI resolves dependencies before the 422
                .andExpect(status().isForbidden());
        assertThat(CALLS).containsExactly("user1");
    }

    @Test
    void directory_administrator_canCreateModifyAndDeleteRecords() throws Exception {
        // Given: the admin manager session
        // When / Then: the full create/modify/delete flow succeeds
        mvc.perform(json(HttpMethod.POST, "/v1/users/", "admin_manager",
                Map.of("username", "B", "password", "B-password", "display_name", "B")))
                .andExpect(status().isOk());
        mvc.perform(json(HttpMethod.PATCH, "/v1/users/B", "admin_manager", Map.of("display_name", "C")))
                .andExpect(status().isOk());
        mvc.perform(as(get("/v1/users/B"), "admin_manager"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.display_name").value("C"));
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/", "admin_manager", Map.of("group_id", "B", "display_name", "B")))
                .andExpect(status().isOk());
        mvc.perform(json(HttpMethod.PATCH, "/v1/orgs/B", "admin_manager", Map.of("display_name", "C")))
                .andExpect(status().isOk());
        mvc.perform(as(get("/v1/orgs/B"), "admin_manager"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.display_name").value("C"));
        mvc.perform(json(HttpMethod.DELETE, "/v1/users/B", "admin_manager", null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        mvc.perform(json(HttpMethod.DELETE, "/v1/orgs/B", "admin_manager", null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
    }

    @Test
    void directory_roleRemoval_appliesToTheExistingSession() throws Exception {
        // Given: user1 is granted the platform admin role
        DECISIONS.put("user1", true);
        mvc.perform(as(get("/v1/users/"), "user1_manager")).andExpect(status().isOk());

        // When: the role is removed while the session stays the same
        DECISIONS.put("user1", false);

        // Then: the next call is refused; both calls queried the authorization service
        mvc.perform(as(get("/v1/users/"), "user1_manager")).andExpect(status().isForbidden());
        assertThat(CALLS).containsExactly("user1", "user1");
    }

    @Test
    void directory_disabledAccount_isRejectedBeforeTheAuthorizationQuery() throws Exception {
        // Given: the admin disables user1
        mvc.perform(json(HttpMethod.PATCH, "/v1/users/user1", "admin_manager", Map.of("status", "disabled")))
                .andExpect(status().isOk());
        CALLS.clear();

        // When
        mvc.perform(as(get("/v1/users/"), "user1_manager"))
                // Then: 401 with the bearer challenge, and no authorization query
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("invalid or expired token"));
        assertThat(CALLS).isEmpty();
    }

    @Test
    void directory_authorizationOutage_doesNotAffectUserIdentityOrRefresh() throws Exception {
        // Given: the authorization service answers 503
        AUTHZ_STATUS.set(503);

        // When / Then: user-surface identity endpoints and refresh keep working
        for (String path : List.of("/v1/auth/me", "/v1/auth/me/orgs", "/v1/auth/user-session",
                "/v1/auth/public_key")) {
            mvc.perform(as(get(path), "user1_user")).andExpect(status().isOk());
        }
        MvcResult refresh = mvc.perform(post("/v1/auth/refresh?surface=user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsBytes(Map.of("refresh_token",
                                BUNDLES.get("user1_user").path("refresh_token").asText()))))
                .andExpect(status().isOk())
                .andReturn();
        String access = JSON.readTree(refresh.getResponse().getContentAsString()).path("access_token").asText();
        assertThat(subjectClaims(access).path("surface").asText()).isEqualTo("user");

        // Then: a user-surface session is refused locally, the admin gets 503 after one query
        mvc.perform(as(get("/v1/users/"), "user1_user")).andExpect(status().isForbidden());
        assertThat(CALLS).isEmpty();
        mvc.perform(as(get("/v1/users/"), "admin_manager"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("authorization service unavailable"));
        assertThat(CALLS).containsExactly("admin");
    }

    @Test
    void orgs_errors_renderFastApiDetail() throws Exception {
        // Given: org g1
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/", "admin_manager", Map.of("group_id", "g1",
                "display_name", "G1"))).andExpect(status().isOk());

        // When / Then: ValueError -> 400 with the message, missing -> 404 "org not found"
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/", "admin_manager", Map.of("group_id", "g1",
                        "display_name", "Again")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("org already exists: g1"));
        mvc.perform(as(get("/v1/orgs/missing"), "admin_manager"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("org not found"));
        mvc.perform(json(HttpMethod.PATCH, "/v1/orgs/missing", "admin_manager", Map.of("display_name", "x")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("org not found"));
        mvc.perform(json(HttpMethod.DELETE, "/v1/orgs/missing", "admin_manager", null))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("org not found"));
        mvc.perform(json(HttpMethod.DELETE, "/v1/orgs/" + IdentityModels.NO_ORG_GROUP_ID, "admin_manager", null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("cannot delete the reserved '无组织' org"));
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/g1/members", "admin_manager", Map.of("user_ids",
                        List.of("ghost"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("user not found: ghost"));
        mvc.perform(json(HttpMethod.DELETE, "/v1/orgs/" + IdentityModels.NO_ORG_GROUP_ID + "/members/admin",
                        "admin_manager", null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("cannot remove members from the no-org group"));
    }

    @Test
    void orgs_membershipEndpoints_returnPythonShapes() throws Exception {
        // Given: org g1
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/", "admin_manager", Map.of("group_id", "g1",
                "display_name", "G1"))).andExpect(status().isOk());

        // When / Then: add, list, user orgs, remove
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/g1/members", "admin_manager", Map.of("user_ids",
                        List.of("user1", "user1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added.length()").value(1))
                .andExpect(jsonPath("$.added[0]").value("user1"));
        mvc.perform(as(get("/v1/orgs/g1/members"), "admin_manager"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users[0].user_id").value("user1"))
                .andExpect(jsonPath("$.users[0].is_admin").value(false));
        mvc.perform(as(get("/v1/users/user1/orgs"), "admin_manager"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.group_ids.length()").value(1))
                .andExpect(jsonPath("$.group_ids[0]").value("g1"));
        mvc.perform(json(HttpMethod.DELETE, "/v1/orgs/g1/members/user1", "admin_manager", null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed").value(true));
        mvc.perform(json(HttpMethod.PUT, "/v1/users/user1/orgs", "admin_manager", Map.of("group_ids",
                        List.of("g1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.group_ids.length()").value(1))
                .andExpect(jsonPath("$.group_ids[0]").value("g1"));
        mvc.perform(json(HttpMethod.PUT, "/v1/users/user1/orgs", "admin_manager", Map.of("group_ids",
                        List.of("nope"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("org not found: nope"));
        mvc.perform(json(HttpMethod.PUT, "/v1/users/user1/orgs", "admin_manager", Map.of()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.group_ids").isEmpty());
    }

    @Test
    void users_lookupsAndErrors_renderFastApiDetail() throws Exception {
        // Given: the seeded users
        // When / Then
        mvc.perform(as(get("/v1/users/by-username/user1"), "admin_manager"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id").value("user1"))
                .andExpect(jsonPath("$.username").value("user1"))
                .andExpect(jsonPath("$.identity_provider").value("local"))
                .andExpect(jsonPath("$.credential").doesNotExist());
        mvc.perform(as(get("/v1/users/by-username/nobody"), "admin_manager"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("user not found"));
        mvc.perform(as(get("/v1/users/by-username/bad name"), "admin_manager"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("username may only contain letters, digits, underscore and "
                        + "hyphen"));
        mvc.perform(as(get("/v1/users/missing"), "admin_manager"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("user not found"));
        mvc.perform(json(HttpMethod.PATCH, "/v1/users/missing", "admin_manager", Map.of("display_name", "x")))
                .andExpect(status().isNotFound());
        mvc.perform(json(HttpMethod.DELETE, "/v1/users/missing", "admin_manager", null))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("user not found"));
        mvc.perform(json(HttpMethod.POST, "/v1/users/", "admin_manager",
                        Map.of("username", "user1", "user_id", "B", "password", "pw", "display_name", "x")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("username already taken: user1"));
        mvc.perform(as(get("/v1/users/?search=USER&is_admin=false&sort_by=user_id&sort_order=asc"),
                        "admin_manager"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].user_id").value("user1"))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.page_size").value(50));
    }

    @Test
    void users_batch_partialSuccessWithOrgResolutionWarnings() throws Exception {
        // Given: org g1 named "Group One"
        mvc.perform(json(HttpMethod.POST, "/v1/orgs/", "admin_manager", Map.of("group_id", "g1",
                "display_name", "Group One"))).andExpect(status().isOk());
        List<Map<String, Object>> rows = List.of(
                Map.of("username", "b1", "password", "pw", "orgs", List.of("g1", " Group One ", "", "ghost")),
                Map.of("username", "b2", "password", "pw", "display_name", "  Bee Two  "),
                Map.of("username", "b1", "password", "pw"),
                Map.of("username", "bad name", "password", "pw"));

        // When
        mvc.perform(json(HttpMethod.POST, "/v1/users/batch", "admin_manager", Map.of("users", rows)))
                // Then: per-row results, failures carry the ValueError text, invalid orgs only warn
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.total").value(4))
                .andExpect(jsonPath("$.summary.ok").value(2))
                .andExpect(jsonPath("$.summary.failed").value(2))
                .andExpect(jsonPath("$.results[0].row").value(1))
                .andExpect(jsonPath("$.results[0].ok").value(true))
                .andExpect(jsonPath("$.results[0].user_id").value("b1"))
                .andExpect(jsonPath("$.results[0].warnings.length()").value(1))
                .andExpect(jsonPath("$.results[0].warnings[0]").value("组织 'ghost' 不存在，已忽略"))
                .andExpect(jsonPath("$.results[1].warnings").isEmpty())
                .andExpect(jsonPath("$.results[2].ok").value(false))
                .andExpect(jsonPath("$.results[2].error").value("user already exists: b1"))
                .andExpect(jsonPath("$.results[2].user_id").doesNotExist())
                .andExpect(jsonPath("$.results[3].username").value("bad name"))
                .andExpect(jsonPath("$.results[3].error")
                        .value("username may only contain letters, digits, underscore and hyphen"));
        assertThat(userService.listOrgIds("b1")).containsExactly("g1");
        assertThat(userService.get("b2").orElseThrow()).containsEntry("display_name", "Bee Two");
    }

    @Test
    void directory_withoutToken_returns401NotAuthenticated() throws Exception {
        // Given / When: no Authorization header
        mvc.perform(get("/v1/orgs/"))
                // Then: OAuth2PasswordBearer's answer, no authorization query
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Not authenticated"));
        assertThat(CALLS).isEmpty();
    }

    private static JsonNode subjectClaims(String jwt) throws IOException {
        String[] parts = jwt.split("\\.");
        return JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    /**
     * Local stand-in for the manager {@code GET /api/v1/authz/me} endpoint: records the token subject and answers
     * from {@link #DECISIONS} with {@link #AUTHZ_STATUS}.
     */
    private static HttpServer startAuthzServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/authz/me", IamRoutersTest::authorize);
            server.start();
            return server;
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot start the authorization stand-in", exc);
        }
    }

    private static void authorize(HttpExchange exchange) throws IOException {
        String token = exchange.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
        String userId = subjectClaims(token).path("sub").asText();
        CALLS.add(userId);
        Map<String, Object> data = Map.of("user_id", userId, "is_platform_admin",
                DECISIONS.getOrDefault(userId, false));
        byte[] body = JSON.writeValueAsBytes(Map.of("code", 200, "data", data));
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(AUTHZ_STATUS.get(), body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
