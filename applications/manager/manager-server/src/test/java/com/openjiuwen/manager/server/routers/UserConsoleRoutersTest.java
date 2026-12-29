/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.core.approval.PendingWorkspaceExpandExistsError;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadService;
import com.openjiuwen.manager.server.core.userconsole.UserConsoleService;
import com.openjiuwen.manager.server.core.userconsole.UserFaceUpstream;
import com.openjiuwen.manager.server.core.userconsole.UserFaceUpstreams;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;

import jakarta.servlet.http.Cookie;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

/**
 * Router-level parity checks of manager_server/routers/user_console_routers.py: status codes, error details,
 * cookies and the nginx {@code auth_request} headers. Also ports the user-console slice of
 * tests/unit_tests/test_management_authentication.py (authentication runs before body validation, a manager
 * session is rejected with 403, an unadmitted instance cannot be selected).
 *
 * @since 2026-12-18
 */
class UserConsoleRoutersTest {
    private static final String BASE = "/api/v1/user-console";

    private AuthGuards guards;

    private UserConsoleService userConsole;

    private UserFaceUpstream upstream;

    private ApprovalService approvals;

    private AuthzService authz;

    private final Map<String, String> env = new HashMap<>();

    private ObjectMapper mapper;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        guards = mock(AuthGuards.class);
        CurrentUser user = new CurrentUser("user", "alice", false, List.of("g-1"), null);
        when(guards.getCurrentUser(nullable(String.class))).thenReturn(user);
        when(guards.requireUserSurface(any())).thenReturn(user);
        userConsole = mock(UserConsoleService.class);
        upstream = mock(UserFaceUpstream.class);
        approvals = mock(ApprovalService.class);
        authz = mock(AuthzService.class);
        mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        build();
    }

    private void build() {
        UserConsoleRouters controller = new UserConsoleRouters(guards, userConsole, upstream, approvals,
                mock(SkillUploadService.class), authz, new Settings(env::get));
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        jakarta.validation.Validator methodValidator = validator.getValidator();
        // The controller is @Validated: in the application Spring Boot's MethodValidationPostProcessor proxies it.
        ProxyFactory proxy = new ProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new MethodValidationInterceptor(methodValidator));
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy(), new PublicUserConsoleRouters())
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setValidator(validator)
                .build();
    }

    private MockHttpServletResponse perform(RequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return mapper.readTree(response.getContentAsByteArray());
    }

    private static RequestBuilder postJson(String path, String body) {
        return post(BASE + path).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void listMyAgentContexts_emptyReasonNull_keptInEnvelope() throws Exception {
        // Given
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("contexts", List.of(Map.of("bot_id", "bot-1")));
        data.put("empty_reason", null);
        when(userConsole.listAccessibleContextsWithMeta("alice", List.of("g-1"), "Bearer t")).thenReturn(data);

        // When
        MockHttpServletResponse response = perform(get(BASE + "/agent-contexts").header("Authorization", "Bearer t"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode body = json(response);
        assertThat(body.get("code").asInt()).isEqualTo(200);
        assertThat(body.get("message").asText()).isEqualTo("success");
        assertThat(body.get("data").has("empty_reason")).isTrue();
        assertThat(body.get("data").get("empty_reason").isNull()).isTrue();
        assertThat(body.get("data").get("contexts").get(0).get("bot_id").asText()).isEqualTo("bot-1");
    }

    @Test
    void setActiveCluster_admitted_setsHttpOnlyCookie() throws Exception {
        // Given
        when(userConsole.userCanAccessInstance("alice", "gw-1", List.of("g-1"))).thenReturn(true);

        // When
        MockHttpServletResponse response = perform(postJson("/active-cluster", "{\"cluster_id\": \" gw-1 \"}"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("data").get("cluster_id").asText()).isEqualTo("gw-1");
        String cookie = response.getHeader("Set-Cookie");
        assertThat(cookie).startsWith("cluster_id=gw-1").contains("Path=/", "HttpOnly", "SameSite=lax",
                "Max-Age=2592000");
    }

    @Test
    void setActiveCluster_notAdmitted_returns403() throws Exception {
        // Given
        when(userConsole.userCanAccessInstance(anyString(), anyString(), any())).thenReturn(false);

        // When
        MockHttpServletResponse response = perform(postJson("/active-cluster", "{\"cluster_id\": \"missing\"}"));

        // Then
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json(response).get("detail").asText()).isEqualTo("instance not admitted");
        assertThat(response.getHeader("Set-Cookie")).isNull();
    }

    @Test
    void setActiveCluster_emptyOrTooLongClusterId_returns422() throws Exception {
        // Given / When / Then
        assertThat(perform(postJson("/active-cluster", "{\"cluster_id\": \"\"}")).getStatus()).isEqualTo(422);
        assertThat(perform(postJson("/active-cluster", "{\"cluster_id\": \"" + "x".repeat(65) + "\"}"))
                .getStatus()).isEqualTo(422);
        assertThat(perform(postJson("/active-cluster", "{}")).getStatus()).isEqualTo(422);
        verifyNoInteractions(userConsole);
    }

    @Test
    void anyRoute_missingToken_returns401BeforeBodyValidation() throws Exception {
        // Given: get_current_user rejects the request
        when(guards.getCurrentUser(nullable(String.class))).thenThrow(
                new HttpException(401, "unauthorized", Map.of("WWW-Authenticate", "Bearer")));

        // When: even an invalid business body must not run a handler before authentication
        MockHttpServletResponse response = perform(postJson("/active-cluster", "{}"));
        MockHttpServletResponse expand = perform(postJson("/workspace/expand-requests", "{}"));

        // Then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(json(response).get("detail").asText()).isEqualTo("unauthorized");
        assertThat(expand.getStatus()).isEqualTo(401);
        verifyNoInteractions(userConsole, approvals);
    }

    @Test
    void anyRoute_managerSession_returns403() throws Exception {
        // Given: require_user_surface rejects a manager-surface token
        when(guards.requireUserSurface(any())).thenThrow(new HttpException(403, "user session required"));

        // When
        MockHttpServletResponse response = perform(get(BASE + "/agent-contexts"));

        // Then
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json(response).get("detail").asText()).isEqualTo("user session required");
        verifyNoInteractions(userConsole);
    }

    @Test
    void clearActiveCluster_noLogin_expiresCookie() throws Exception {
        // Given: the public router has no guard (tokens may be expired on logout)
        when(guards.getCurrentUser(nullable(String.class))).thenThrow(new HttpException(401, "unauthorized"));

        // When
        MockHttpServletResponse response = perform(delete(BASE + "/active-cluster"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("data").get("cleared").asBoolean()).isTrue();
        assertThat(response.getHeader("Set-Cookie")).startsWith("cluster_id=").contains("Max-Age=0", "Path=/",
                "HttpOnly", "SameSite=lax");
    }

    @Test
    void resolveUserFaceUpstream_resolved_returnsUpstreamHeaders() throws Exception {
        // Given
        when(authz.isPlatformAdmin("alice")).thenReturn(false);
        when(upstream.resolveUserFaceUpstreams("alice", List.of("g-1"), "gw-1", false))
                .thenReturn(new UserFaceUpstreams("http://gw:19002", "http://gw:19000"));

        // When
        MockHttpServletResponse response = perform(get(BASE + "/user-face-upstream")
                .cookie(new Cookie("cluster_id", "gw-1")));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("X-Gateway-Http-Upstream")).isEqualTo("http://gw:19002");
        assertThat(response.getHeader("X-Gateway-Ws-Upstream")).isEqualTo("http://gw:19000");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getContentAsByteArray()).isEmpty();
    }

    @Test
    void resolveUserFaceUpstream_notAdmittedOrMissing_returns403() throws Exception {
        // Given
        when(upstream.resolveUserFaceUpstreams(anyString(), any(), eq("denied"), anyBoolean()))
                .thenThrow(new SecurityException("instance not admitted: denied"));
        when(upstream.resolveUserFaceUpstreams(anyString(), any(), eq("gone"), anyBoolean()))
                .thenThrow(new NoSuchElementException("instance not found: gone"));

        // When
        MockHttpServletResponse denied = perform(get(BASE + "/user-face-upstream")
                .cookie(new Cookie("cluster_id", "denied")));
        MockHttpServletResponse gone = perform(get(BASE + "/user-face-upstream")
                .cookie(new Cookie("cluster_id", "gone")));

        // Then: auth_request turns anything but 401/403 into 500, so both are 403
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(json(denied).get("detail").asText()).isEqualTo("instance not admitted: denied");
        assertThat(gone.getStatus()).isEqualTo(403);
        assertThat(json(gone).get("detail").asText()).isEqualTo("instance not found: gone");
    }

    @Test
    void resolveUserFaceUpstream_platformAdmin_bypassesAdmissionWithCachedCheck() throws Exception {
        // Given
        when(authz.isPlatformAdmin("alice")).thenReturn(true);
        when(upstream.resolveUserFaceUpstreams("alice", List.of("g-1"), null, true))
                .thenReturn(new UserFaceUpstreams("http://a", "http://b"));

        // When
        perform(get(BASE + "/user-face-upstream"));
        MockHttpServletResponse response = perform(get(BASE + "/user-face-upstream"));

        // Then: the platform_admin decision is cached per uid
        assertThat(response.getStatus()).isEqualTo(200);
        verify(authz, times(1)).isPlatformAdmin("alice");
        verify(upstream, times(2)).resolveUserFaceUpstreams("alice", List.of("g-1"), null, true);
    }

    @Test
    void resolveUserFaceUpstream_adminCheckFails_degradesWithoutCaching() throws Exception {
        // Given: a DB error in is_platform_admin
        when(authz.isPlatformAdmin("alice")).thenThrow(new IllegalStateException("pool exhausted"));
        when(upstream.resolveUserFaceUpstreams("alice", List.of("g-1"), null, false))
                .thenReturn(new UserFaceUpstreams("http://a", "http://b"));

        // When
        MockHttpServletResponse first = perform(get(BASE + "/user-face-upstream"));
        perform(get(BASE + "/user-face-upstream"));

        // Then: bypass_admission=False and the failure is retried on the next request
        assertThat(first.getStatus()).isEqualTo(200);
        verify(authz, times(2)).isPlatformAdmin("alice");
        verify(upstream, times(2)).resolveUserFaceUpstreams("alice", List.of("g-1"), null, false);
    }

    private static String expandBody() {
        return "{\"cluster_id\": \"gw-1\", \"group_id\": \"g-1\", \"bot_id\": \"bot-1\","
                + " \"requested_limit_bytes\": 2048, \"reason\": \"more\", \"approver_id\": \"bob\"}";
    }

    @Test
    void submitWorkspaceExpand_featureDisabled_returns403() throws Exception {
        // Given: WORKSPACE_QUOTA_ENABLED defaults to false

        // When
        MockHttpServletResponse response = perform(postJson("/workspace/expand-requests", expandBody()));

        // Then
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json(response).get("detail").asText()).isEqualTo("WORKSPACE_QUOTA_FEATURE_DISABLED");
        verifyNoInteractions(userConsole, approvals);
    }

    @Test
    void submitWorkspaceExpand_contextNotAdmitted_returns403() throws Exception {
        // Given
        env.put("WORKSPACE_QUOTA_ENABLED", "true");
        build();
        when(userConsole.userCanAccessContext("alice", "gw-1", "g-1", "bot-1", List.of("g-1"), "Bearer t"))
                .thenReturn(false);

        // When
        MockHttpServletResponse response = perform(post(BASE + "/workspace/expand-requests")
                .header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON).content(expandBody()));

        // Then
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json(response).get("detail").asText()).isEqualTo("context not admitted");
        verifyNoInteractions(approvals);
    }

    @Test
    void submitWorkspaceExpand_pendingExists_returns409WithOrderNum() throws Exception {
        // Given
        env.put("WORKSPACE_QUOTA_ENABLED", "true");
        build();
        when(userConsole.userCanAccessContext(anyString(), anyString(), anyString(), anyString(), any(),
                nullable(String.class))).thenReturn(true);
        PendingWorkspaceExpandExistsError pending = new PendingWorkspaceExpandExistsError("apr_1");
        when(approvals.submitFromUserConsole(eq("alice"), eq("g-1"), eq("bot-1"), eq("gw-1"), anyLong(),
                eq("more"), isNull(), eq("bob"))).thenThrow(pending);

        // When
        MockHttpServletResponse response = perform(postJson("/workspace/expand-requests", expandBody()));

        // Then
        assertThat(response.getStatus()).isEqualTo(409);
        JsonNode detail = json(response).get("detail");
        assertThat(detail.get("code").asText()).isEqualTo(pending.getCode());
        assertThat(detail.get("message").asText()).isEqualTo(pending.getMessage());
        assertThat(detail.get("order_num").asText()).isEqualTo("apr_1");
    }

    @Test
    void submitWorkspaceExpand_valueError_returns400() throws Exception {
        // Given
        env.put("WORKSPACE_QUOTA_ENABLED", "true");
        build();
        when(userConsole.userCanAccessContext(anyString(), anyString(), anyString(), anyString(), any(),
                nullable(String.class))).thenReturn(true);
        when(approvals.submitFromUserConsole(anyString(), anyString(), anyString(), anyString(), anyLong(),
                anyString(), nullable(Long.class), anyString()))
                .thenThrow(new IllegalArgumentException("requested limit must exceed current limit"));

        // When
        MockHttpServletResponse response = perform(postJson("/workspace/expand-requests", expandBody()));

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(json(response).get("detail").asText()).isEqualTo("requested limit must exceed current limit");
    }

    @Test
    void listApprovalCandidates_excludesCurrentUser() throws Exception {
        // Given
        when(approvals.listApproverCandidates("alice")).thenReturn(List.of(Map.of("user_id", "bob")));

        // When
        MockHttpServletResponse response = perform(get(BASE + "/approvals/candidates"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("data").get("items").get(0).get("user_id").asText()).isEqualTo("bob");
    }

    @Test
    void listMyApprovals_invalidStatus_returns422() throws Exception {
        // Given / When / Then
        assertThat(perform(get(BASE + "/approvals/mine").param("status", "bogus")).getStatus()).isEqualTo(422);
        assertThat(perform(get(BASE + "/approvals/mine").param("search", "x".repeat(129))).getStatus())
                .isEqualTo(422);
        verifyNoInteractions(approvals);
    }

    @Test
    void listMyApprovals_filters_passedThrough() throws Exception {
        // Given
        when(approvals.listMine("alice", "workspace_quota_expand", "cancelled", "apr"))
                .thenReturn(List.of(Map.of("order_num", "apr_1")));

        // When
        MockHttpServletResponse response = perform(get(BASE + "/approvals/mine")
                .param("business_type", "workspace_quota_expand").param("status", "cancelled")
                .param("search", "apr"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("data").get("items").get(0).get("order_num").asText()).isEqualTo("apr_1");
    }

    @Test
    void listSkillUploadRequests_emptyScope_returns422() throws Exception {
        // Given / When: FastAPI rejects "?scope=" for the Literal; Spring must not substitute the default
        MockHttpServletResponse response = perform(get(BASE + "/skills/upload-requests").param("scope", ""));

        // Then
        assertThat(response.getStatus()).isEqualTo(422);
    }

    @Test
    void cancelMyApproval_missingOrder_returns404() throws Exception {
        // Given
        when(approvals.cancel("apr_x", "alice")).thenReturn(Optional.empty());

        // When
        MockHttpServletResponse response = perform(post(BASE + "/approvals/apr_x/cancel"));

        // Then
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(json(response).get("detail").asText()).isEqualTo("approval order not found");
    }

    @Test
    void cancelMyApproval_permissionAndValueErrors_mappedTo403And400() throws Exception {
        // Given
        when(approvals.cancel("apr_other", "alice")).thenThrow(new SecurityException("only applicant can cancel"));
        when(approvals.cancel("apr_done", "alice")).thenThrow(new IllegalArgumentException("not pending"));
        when(approvals.cancel("apr_ok", "alice"))
                .thenReturn(Optional.of(Map.of("order_num", "apr_ok", "status", "cancelled")));

        // When
        MockHttpServletResponse other = perform(post(BASE + "/approvals/apr_other/cancel"));
        MockHttpServletResponse done = perform(post(BASE + "/approvals/apr_done/cancel"));
        MockHttpServletResponse ok = perform(post(BASE + "/approvals/apr_ok/cancel"));

        // Then
        assertThat(other.getStatus()).isEqualTo(403);
        assertThat(json(other).get("detail").asText()).isEqualTo("only applicant can cancel");
        assertThat(done.getStatus()).isEqualTo(400);
        assertThat(json(done).get("detail").asText()).isEqualTo("not pending");
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(json(ok).get("data").get("status").asText()).isEqualTo("cancelled");
    }
}
