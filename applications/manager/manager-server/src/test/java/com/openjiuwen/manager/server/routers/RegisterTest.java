/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.security.InvalidTokenError;
import com.openjiuwen.manager.server.security.JwtVerify;
import com.openjiuwen.manager.server.security.PublicKeyUnavailableError;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of manager_server/tests/unit_tests/test_management_authentication.py (route-tree coverage and the
 * authentication boundary of {@code router_register}): every mapped route falls into the Python dependency
 * chain of its router, and the route-tree guard runs before body binding and the handler.
 *
 * @since 2026-12-18
 */
class RegisterTest {
    private static final String ROUTERS_PACKAGE = "com.openjiuwen.manager.server.routers";

    private static final Set<String> PUBLIC = Set.of(
        "GET /", "GET /api/health", "GET /api/dev-mode", "GET /api/manager-ws/status",
        "DELETE /api/v1/user-console/active-cluster");

    /** Python routers mounted with {@code get_current_user} only (permission-based APIs). */
    private static final Set<String> CURRENT_USER_ROUTERS = Set.of("AuthzRouters", "ApprovalRouters", "QuotaRouters");

    @TempDir
    Path dir;

    private DbHandler handler;

    private MockMvc mvc;

    private JwtVerify jwtVerify;

    /**
     * Stand-ins for business routes of each subtree; they only echo the resolved user.
     */
    @RestController
    static class StubRoutes {
        @GetMapping("/api/v1/instances/")
        Map<String, Object> listInstances(CurrentUser user) {
            return Map.of("user", user.userId());
        }

        @PostMapping("/api/v1/instances/{clusterId}/workspace-quota/policies")
        Map<String, Object> createPolicy(@PathVariable("clusterId") String clusterId,
            @RequestBody Map<String, Object> body) {
            return Map.of("cluster_id", clusterId);
        }

        @GetMapping("/api/v1/authz/me")
        Map<String, Object> me(CurrentUser user) {
            return Map.of("user_id", user.userId(), "groups", user.groups());
        }

        @GetMapping("/api/v1/user-console/agent-contexts")
        Map<String, Object> agentContexts() {
            return Map.of("ok", true);
        }

        @DeleteMapping("/api/v1/user-console/active-cluster")
        Map<String, Object> clearActiveCluster() {
            return Map.of("ok", true);
        }
    }

    @BeforeEach
    void setUp() {
        handler = AuthTestSupport.database(dir);
        jwtVerify = mock(JwtVerify.class);
        doThrow(new InvalidTokenError("Not enough segments")).when(jwtVerify).decodeToken(anyString());
        doReturn(claims("admin", "manager")).when(jwtVerify).decodeToken("admin-manager");
        doReturn(claims("admin", "user")).when(jwtVerify).decodeToken("admin-user");
        doReturn(claims("regular", "manager")).when(jwtVerify).decodeToken("regular-manager");
        AuthGuards guards = new AuthGuards(jwtVerify, handler);
        Register register = new Register(new DevMode(Settings.of(Map.of())), guards);
        mvc = MockMvcBuilders.standaloneSetup(register, new StubRoutes())
            .addMappedInterceptors(new String[] {Register.API_V1_PREFIX, Register.API_V1_PREFIX + "/**"},
                new Register.RouteTreeGuard(guards))
            .setCustomArgumentResolvers(new Register.CurrentUserResolver(guards))
            .setControllerAdvice(new AppErrorModule())
            .build();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static Map<String, Object> claims(String subject, String surface) {
        return Map.of("sub", subject, "surface", surface, "groups", List.of("g1"));
    }

    // ------------------------------------------------------------------ route coverage

    private static List<String[]> mappedRoutes() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String[]> routes = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(ROUTERS_PACKAGE)) {
            Class<?> type = Class.forName(definition.getBeanClassName());
            if (!type.getPackageName().equals(ROUTERS_PACKAGE) || type.getEnclosingClass() != null) {
                continue;
            }
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String[] prefixes = base == null || base.path().length == 0 ? new String[] {""} : base.path();
            for (Method method : type.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                for (String prefix : prefixes) {
                    for (String path : mapping.path().length == 0 ? new String[] {""} : mapping.path()) {
                        for (RequestMethod verb : mapping.method()) {
                            routes.add(new String[] {type.getSimpleName(), verb.name(), prefix + path});
                        }
                    }
                }
            }
        }
        return routes;
    }

    @Test
    void classify_everyMappedRoute_matchesPythonRouterTree() throws ClassNotFoundException {
        // Given
        List<String[]> routes = mappedRoutes();
        Set<String> observed = new HashSet<>();

        // When / Then
        assertThat(routes).hasSizeGreaterThan(150);
        for (String[] route : routes) {
            String owner = route[0];
            String key = route[1] + " " + route[2];
            assertThat(observed.add(key)).as("duplicate route: %s", key).isTrue();
            String concrete = route[2].replaceAll("\\{[^}]+}", "security-missing").replace("/**", "/auth/x");
            Register.Guard guard = Register.classify(route[1], concrete);
            Register.Guard expected;
            if (PUBLIC.contains(key) || owner.equals("IdentityProxy")) {
                expected = Register.Guard.PUBLIC;
            } else if (owner.equals("UserConsoleRouters")) {
                expected = Register.Guard.USER_SURFACE;
            } else if (CURRENT_USER_ROUTERS.contains(owner)) {
                expected = Register.Guard.CURRENT_USER;
            } else {
                expected = Register.Guard.ADMIN;
            }
            assertThat(guard).as("%s (%s)", key, owner).isEqualTo(expected);
        }
        assertThat(observed).containsAll(PUBLIC);
    }

    @Test
    void classify_pathsOutsideApiV1_public() {
        // Given / When / Then
        assertThat(Register.classify("GET", "/api/health")).isEqualTo(Register.Guard.PUBLIC);
        assertThat(Register.classify("POST", "/idp/v1/auth/login")).isEqualTo(Register.Guard.PUBLIC);
        assertThat(Register.classify("GET", "/api/v1x")).isEqualTo(Register.Guard.PUBLIC);
        assertThat(Register.classify("PUT", "/api/v1/user-console/active-cluster"))
            .isEqualTo(Register.Guard.USER_SURFACE);
        assertThat(Register.classify("GET", "/api/v1/instances/a/team-swarmflow/policies"))
            .isEqualTo(Register.Guard.CURRENT_USER);
        assertThat(Register.classify("GET", "/api/v1/instances/a/link-binding")).isEqualTo(Register.Guard.ADMIN);
    }

    // ------------------------------------------------------------------ system routes

    @Test
    void systemRoutes_noToken_served() throws Exception {
        // Given / When / Then
        mvc.perform(get("/"))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"message\": \"JiuwenClaw Manager API\", \"docs\": \"/docs\","
                + " \"health\": \"/api/health\"}", true));
        mvc.perform(get("/api/health"))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"status\": \"ok\"}", true));
        mvc.perform(get("/api/dev-mode"))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"offline\": false}", true));
        mvc.perform(get("/api/manager-ws/status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.running").value(false))
            .andExpect(jsonPath("$.registered_cluster_ids").isEmpty())
            .andExpect(jsonPath("$.pid").isNumber())
            .andExpect(jsonPath("$.transport").value("http"));
    }

    // ------------------------------------------------------------------ authentication boundary

    @Test
    void protectedRoutes_missingOrInvalidToken_unauthorizedBeforeBodyBinding() throws Exception {
        // Given
        List<org.springframework.test.web.servlet.RequestBuilder> requests = new ArrayList<>();
        for (String auth : new String[] {null, "Bearer invalid"}) {
            var list = get("/api/v1/instances/");
            var quota = post("/api/v1/instances/security-missing/workspace-quota/policies")
                .contentType(MediaType.APPLICATION_JSON).content("{not json");
            var me = get("/api/v1/authz/me");
            var console = get("/api/v1/user-console/agent-contexts");
            if (auth != null) {
                list.header("Authorization", auth);
                quota.header("Authorization", auth);
                me.header("Authorization", auth);
                console.header("Authorization", auth);
            }
            requests.addAll(List.of(list, quota, me, console));
        }

        // When / Then
        for (var request : requests) {
            mvc.perform(request)
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().json("{\"detail\": \"unauthorized\"}", true));
        }
    }

    @Test
    void unknownApiRoute_noToken_notFound() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/future"))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\": \"Not Found\"}", true));
        mvc.perform(get("/api/v1/instances"))
            .andExpect(status().isNotFound());
    }

    @Test
    void publicLogoutCleanup_expiredOrMissingToken_served() throws Exception {
        // Given / When / Then
        mvc.perform(delete("/api/v1/user-console/active-cluster").header("Authorization", "Bearer expired"))
            .andExpect(status().isOk());
        mvc.perform(delete("/api/v1/user-console/active-cluster"))
            .andExpect(status().isOk());
    }

    @Test
    void sameAdminIdentity_requiresCorrectSessionSurface() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/instances/").header("Authorization", "Bearer admin-manager"))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"user\": \"admin\"}", true));
        mvc.perform(get("/api/v1/instances/").header("Authorization", "Bearer admin-user"))
            .andExpect(status().isForbidden())
            .andExpect(content().json("{\"detail\": \"manager session required\"}", true));
        mvc.perform(get("/api/v1/user-console/agent-contexts").header("Authorization", "Bearer admin-manager"))
            .andExpect(status().isForbidden())
            .andExpect(content().json("{\"detail\": \"user session required\"}", true));
        mvc.perform(get("/api/v1/user-console/agent-contexts").header("Authorization", "Bearer admin-user"))
            .andExpect(status().isOk());
    }

    @Test
    void regularManager_noRole_adminSubtreeForbiddenPermissionTreeReachable() throws Exception {
        // Given
        String auth = "Bearer regular-manager";

        // When / Then
        mvc.perform(get("/api/v1/instances/").header("Authorization", auth))
            .andExpect(status().isForbidden())
            .andExpect(content().json("{\"detail\": \"admin required\"}", true));
        mvc.perform(get("/api/v1/authz/me").header("Authorization", auth))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"user_id\": \"regular\", \"groups\": [\"g1\"]}", true));
        mvc.perform(post("/api/v1/instances/c1/workspace-quota/policies").header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk());
    }

    @Test
    void publicKeyOutage_protectedRoute_serviceUnavailable() throws Exception {
        // Given
        doThrow(new PublicKeyUnavailableError("test outage", new IOException("down")))
            .when(jwtVerify).decodeToken("admin-manager");

        // When / Then
        mvc.perform(get("/api/v1/instances/").header("Authorization", "Bearer admin-manager"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(content().json("{\"detail\": \"authentication service unavailable\"}", true));
    }

    @Test
    void cookieOrIdentityHeaders_cannotReplaceBearer() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/instances/")
                .cookie(new jakarta.servlet.http.Cookie("openjiuwen_access_token", "admin-manager"))
                .header("X-User-Id", "admin")
                .header("X-Is-Admin", "true"))
            .andExpect(status().isUnauthorized());
    }
}
