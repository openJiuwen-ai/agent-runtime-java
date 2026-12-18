/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.manager.server.security.InvalidTokenError;
import com.openjiuwen.manager.server.security.JwtVerify;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Tests of manager_server/routers/authz_routers.py ported to {@link AuthzRouters}.
 *
 * <p>Covers the authz cases of tests/unit_tests/test_management_authentication.py (401 before validation, the
 * {@code iam:role:read}/{@code iam:role:write} split, surface checks, local roles not implying IAM permissions)
 * with a standalone MockMvc, the real {@link AuthGuards} on a mocked {@link JwtVerify} (token text
 * {@code surface:sub}) and a SQLite temp database.
 *
 * @since 2026-12-18
 */
class AuthzRoutersTest {
    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private AuthzService authz;

    private MockMvc mvc;

    static ObjectMapper snakeCaseMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);
    }

    /** A {@link JwtVerify} mock: token {@code surface:sub} yields those claims; anything else is invalid. */
    static JwtVerify fakeJwt() {
        JwtVerify jwt = mock(JwtVerify.class);
        when(jwt.decodeToken(anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            String[] parts = token.split(":", 2);
            if (parts.length != 2) {
                throw new InvalidTokenError("bad token");
            }
            return Map.of("surface", parts[0], "sub", parts[1]);
        });
        return jwt;
    }

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("authz.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition def : AuthzModels.AUTHZ_TABLE_DEFINITIONS) {
            handler.initTable(def);
        }
        new Service().seedAuthzDefaults(handler);
        authz = new AuthzService(handler);
        AuthGuards guards = new AuthGuards(fakeJwt(), handler);
        mvc = MockMvcBuilders.standaloneSetup(new AuthzRouters(guards, authz))
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(snakeCaseMapper()))
                .build();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static String bearer(String surface, String sub) {
        return "Bearer " + surface + ":" + sub;
    }

    private void createReader(List<String> permissions, String userId) {
        authz.createRole(new AuthzService.RoleCreateParams("reader", "Reader", null, "admin", permissions,
                "admin"));
        authz.assignRoleUsers("reader", List.of(userId), "admin", null);
    }

    @Test
    void anyRoute_missingOrInvalidToken_returns401BeforeValidation() throws Exception {
        // Given no token or an invalid one, with an invalid body
        // When / Then
        mvc.perform(post("/api/v1/authz/roles").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(jsonPath("$.detail").value("unauthorized"));
        mvc.perform(get("/api/v1/authz/me").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/v1/authz/roles/x/users").header("Authorization", "Bearer invalid")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void getMe_userSurfaceWithoutRoles_returnsEmptyAuthorization() throws Exception {
        // Given a user-surface session (any logged-in surface may call /authz/me)
        // When / Then
        mvc.perform(get("/api/v1/authz/me").header("Authorization", bearer("user", "alice")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.user_id").value("alice"))
                .andExpect(jsonPath("$.data.role_ids").isEmpty())
                .andExpect(jsonPath("$.data.permissions").isEmpty())
                .andExpect(jsonPath("$.data.manager_access").value(false))
                .andExpect(jsonPath("$.data.is_platform_admin").value(false));
    }

    @Test
    void getMe_seededAdmin_returnsSortedPermissions() throws Exception {
        // Given the seeded admin user
        // When / Then
        mvc.perform(get("/api/v1/authz/me").header("Authorization", bearer("manager", "admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role_ids[0]").value("platform_admin"))
                .andExpect(jsonPath("$.data.permissions[0]").value("approval:act"))
                .andExpect(jsonPath("$.data.permissions[7]").value("quota:write"))
                .andExpect(jsonPath("$.data.manager_access").value(true))
                .andExpect(jsonPath("$.data.is_platform_admin").value(true));
    }

    @Test
    void listRoles_localAdminRoleWithoutIamPermission_returns403() throws Exception {
        // Given a custom admin-scope role carrying only quota:read
        createReader(List.of("quota:read"), "regular");

        // When / Then
        mvc.perform(get("/api/v1/authz/roles").header("Authorization", bearer("manager", "regular")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("permission required: iam:role:read"));
        mvc.perform(get("/api/v1/authz/roles").header("Authorization", bearer("user", "admin")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("manager session required"));
    }

    @Test
    void writeRoutes_readOnlyPermission_returns403WritePermission() throws Exception {
        // Given a role with iam:role:read only
        createReader(List.of("iam:role:read"), "viewer");

        // When / Then: reads pass, writes need iam:role:write
        mvc.perform(get("/api/v1/authz/roles/reader").header("Authorization", bearer("manager", "viewer")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role_id").value("reader"))
                .andExpect(jsonPath("$.data.user_ids[0]").value("viewer"));
        mvc.perform(delete("/api/v1/authz/roles/reader").header("Authorization", bearer("manager", "viewer")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("permission required: iam:role:write"));
    }

    @Test
    void roleLifecycle_adminCalls_matchPythonResponses() throws Exception {
        String admin = bearer("manager", "admin");

        // Given / When: create with a bad permission -> 400 with the ValueError text
        mvc.perform(post("/api/v1/authz/roles").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role_id\": \"ops\", \"name\": \"Ops\", \"permission_ids\": [\"nope\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("permission not found or disabled: nope"));

        // When: create a valid role (scope defaults to admin)
        mvc.perform(post("/api/v1/authz/roles").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role_id\": \"ops\", \"name\": \"Ops\", \"permission_ids\": [\"quota:read\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scope").value("admin"))
                .andExpect(jsonPath("$.data.permission_ids[0]").value("quota:read"))
                .andExpect(jsonPath("$.data.created_at", Matchers.endsWith("Z")));

        // Then: list with paging metadata
        mvc.perform(get("/api/v1/authz/roles").param("page_size", "1").param("sort_by", "role_id")
                .param("sort_order", "asc").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.page_size").value(1))
                .andExpect(jsonPath("$.data.items[0].role_id").value("ops"));

        // When: assign users with an expiry, then replace the list
        mvc.perform(post("/api/v1/authz/roles/ops/users").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_ids\": [\"u1\", \"u2\"], \"expires_at\": \"2999-01-01T00:00:00Z\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.assignee_count").value(2));
        mvc.perform(get("/api/v1/authz/roles/ops/users").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].expires_at").value("2999-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.data.items[0].granted_by").value("admin"));
        mvc.perform(post("/api/v1/authz/roles/ops/users").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_ids\": [\"u1\"], \"expires_at\": \"2001-01-01T00:00:00Z\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("expires_at must be in the future"));
        mvc.perform(put("/api/v1/authz/roles/ops/users").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"user_ids\": [\"u3\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user_ids[0]").value("u3"))
                .andExpect(jsonPath("$.data.assignee_count").value(1));

        // When: patch the system role's enabled flag -> 400; patch the custom role -> 200
        mvc.perform(patch("/api/v1/authz/roles/platform_admin").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\": false}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("system role enabled cannot be modified"));
        mvc.perform(patch("/api/v1/authz/roles/ops").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"description\": \" d \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.description").value("d"));

        // When: delete
        mvc.perform(delete("/api/v1/authz/roles/ops").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role_id").value("ops"))
                .andExpect(jsonPath("$.data.deleted").value(true));
        mvc.perform(delete("/api/v1/authz/roles/platform_admin").header("Authorization", admin))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("system role cannot be deleted"));
    }

    @Test
    void unknownRole_everyRoleRoute_returns404RoleNotFound() throws Exception {
        String admin = bearer("manager", "admin");

        // Given / When / Then
        mvc.perform(get("/api/v1/authz/roles/missing").header("Authorization", admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("role not found"));
        mvc.perform(get("/api/v1/authz/roles/missing/users").header("Authorization", admin))
                .andExpect(status().isNotFound());
        mvc.perform(patch("/api/v1/authz/roles/missing").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/authz/roles/missing").header("Authorization", admin))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/authz/roles/missing/users").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"user_ids\": [\"u1\"]}"))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/authz/roles/missing/users").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"user_ids\": []}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void listPermissions_scopeFilter_returnsItems() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/authz/permissions").param("search", "approval")
                .header("Authorization", bearer("manager", "admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].permission_id").value("approval:act"))
                .andExpect(jsonPath("$.data.items[0].enabled").value(true));
        mvc.perform(get("/api/v1/authz/permissions").param("scope", "user")
                .header("Authorization", bearer("manager", "admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void validationErrors_authenticatedAdmin_return422() throws Exception {
        String admin = bearer("manager", "admin");

        // Given / When / Then: pydantic constraints map to 422 with FastAPI ["query", name] locations
        mvc.perform(get("/api/v1/authz/roles").param("page_size", "500").header("Authorization", admin))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail[0].loc[0]").value("query"))
                .andExpect(jsonPath("$.detail[0].loc[1]").value("page_size"));
        mvc.perform(get("/api/v1/authz/permissions").param("scope", "other").header("Authorization", admin))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail[0].loc[1]").value("scope"));
        mvc.perform(get("/api/v1/authz/roles/platform_admin/users").param("page", "0")
                .header("Authorization", admin))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail[0].loc[1]").value("page"));
        mvc.perform(post("/api/v1/authz/roles").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"role_id\": \"bad id\", \"name\": \"x\"}"))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(post("/api/v1/authz/roles/platform_admin/users").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"user_ids\": []}"))
                .andExpect(status().isUnprocessableContent());
    }
}
