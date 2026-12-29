/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.manager.server.core.quota.TeamQuotaPolicyService;
import com.openjiuwen.manager.server.core.quota.TeamSwarmflowPolicyService;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicyService;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaUsageService;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.schemas.CommonSchemas;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyListQuery;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaUsageListQuery;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * HTTP tests for {@link QuotaRouters} (port of manager_server/routers/quota_routers.py). Ports the quota parts of
 * tests/unit_tests/test_management_authentication.py (GET needs {@code quota:read}, writes need
 * {@code quota:write}, authentication runs before body validation) and the router-level checks of
 * test_workspace_quota_policy.py (byte upper bound is a 422), and pins the FastAPI status codes and
 * {@code {"detail": ...}} bodies of every handler. Services and guards are Mockito fakes behind a standalone MockMvc
 * with the app's Jackson conventions and exception advice.
 *
 * @since 2026-12-18
 */
class QuotaRoutersTest {
    private static final String BASE = "/api/v1/instances/c1";

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private AuthGuards guards;

    private WorkspaceQuotaPolicyService workspaceSvc;

    private WorkspaceQuotaUsageService usageSvc;

    private TeamQuotaPolicyService teamSvc;

    private TeamSwarmflowPolicyService swarmflowSvc;

    private ObjectMapper json;

    private CurrentUser user;

    @BeforeEach
    void setUp() {
        guards = mock(AuthGuards.class);
        workspaceSvc = mock(WorkspaceQuotaPolicyService.class);
        usageSvc = mock(WorkspaceQuotaUsageService.class);
        teamSvc = mock(TeamQuotaPolicyService.class);
        swarmflowSvc = mock(TeamSwarmflowPolicyService.class);
        user = new CurrentUser("manager", " u1 ", false, List.of(), null);
        when(guards.getCurrentUser(any())).thenReturn(user);
        when(guards.requireManagerSurface(user)).thenReturn(user);
        when(guards.requirePermission(eq(user), anyString())).thenReturn(user);
        json = Jackson2ObjectMapperBuilder.json()
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                .build();
    }

    private MockMvc mvc(boolean workspaceQuotaEnabled) {
        Settings settings = Settings.of(Map.of("WORKSPACE_QUOTA_ENABLED", String.valueOf(workspaceQuotaEnabled)));
        QuotaRouters routers = new QuotaRouters(guards, settings, workspaceSvc, usageSvc, teamSvc, swarmflowSvc);
        return MockMvcBuilders.standaloneSetup(routers)
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new StringHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    private MockHttpServletResponse call(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer t")).andReturn().getResponse();
    }

    private MockHttpServletResponse send(MockMvc mvc, MockHttpServletRequestBuilder request, Object body)
            throws Exception {
        return call(mvc, request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(), MAP);
    }

    private static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    // ------------------------------------------------------------------ guards

    @Test
    void anyRoute_methodSelectsPermission_readForGetAndWriteForWrites() throws Exception {
        // Given
        MockMvc mvc = mvc(true);
        when(teamSvc.listPolicies("c1")).thenReturn(mapOf("items", List.of(), "total", 0));

        // When
        call(mvc, get(BASE + "/team-quota/policies"));
        call(mvc, delete(BASE + "/team-swarmflow/policies/p1"));

        // Then
        ArgumentCaptor<String> permissions = ArgumentCaptor.forClass(String.class);
        verify(guards, org.mockito.Mockito.times(2)).requirePermission(eq(user), permissions.capture());
        assertThat(permissions.getAllValues()).containsExactly("quota:read", "quota:write");
    }

    @Test
    void createWorkspacePolicy_unauthenticated_returns401BeforeBodyValidation() throws Exception {
        // Given
        when(guards.getCurrentUser(any())).thenThrow(
                new HttpException(401, "unauthorized", Map.of("WWW-Authenticate", "Bearer")));

        // When: an invalid body must not be validated before authentication
        MockHttpServletResponse response = send(mvc(true), post(BASE + "/workspace-quota/policies"), Map.of());

        // Then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(body(response)).isEqualTo(Map.of("detail", "unauthorized"));
    }

    @Test
    void createWorkspacePolicy_missingWritePermission_returns403() throws Exception {
        // Given: a reader (quota:read only)
        when(guards.requirePermission(user, "quota:write"))
                .thenThrow(new HttpException(403, "permission required: quota:write"));

        // When
        MockHttpServletResponse response = send(mvc(true), post(BASE + "/workspace-quota/policies"), Map.of());

        // Then
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(body(response)).isEqualTo(Map.of("detail", "permission required: quota:write"));
    }

    // ------------------------------------------------------------------ workspace quota

    @Test
    void workspaceRoutes_featureDisabled_return403AfterValidation() throws Exception {
        // Given
        MockMvc mvc = mvc(false);

        // When
        MockHttpServletResponse list = call(mvc, get(BASE + "/workspace-quota/policies"));
        MockHttpServletResponse usage = call(mvc, get(BASE + "/workspace-quota/usage"));
        MockHttpServletResponse invalid = send(mvc, post(BASE + "/workspace-quota/policies"), Map.of());

        // Then
        assertThat(list.getStatus()).isEqualTo(403);
        assertThat(body(list)).isEqualTo(Map.of("detail", "WORKSPACE_QUOTA_FEATURE_DISABLED"));
        assertThat(usage.getStatus()).isEqualTo(403);
        assertThat(invalid.getStatus()).isEqualTo(422);
        verify(workspaceSvc, never()).listPolicies(anyString(), any());
    }

    @Test
    void listWorkspacePolicies_queryParams_boundBySnakeCaseNames() throws Exception {
        // Given
        when(workspaceSvc.listPolicies(eq("c1"), any())).thenReturn(mapOf("items", List.of(), "total", 0));

        // When
        MockHttpServletResponse response = call(mvc(true), get(BASE + "/workspace-quota/policies")
                .param("policy_id", "p").param("enabled", "true").param("sort_by", "priority")
                .param("sort_order", "desc").param("page", "2").param("page_size", "5"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(body(response)).isEqualTo(
                mapOf("code", 200, "message", "success", "data", mapOf("items", List.of(), "total", 0)));
        ArgumentCaptor<WorkspaceQuotaPolicyListQuery> query = ArgumentCaptor.forClass(
                WorkspaceQuotaPolicyListQuery.class);
        verify(workspaceSvc).listPolicies(eq("c1"), query.capture());
        assertThat(query.getValue()).isEqualTo(
                new WorkspaceQuotaPolicyListQuery("p", true, null, "priority", "desc", 2, 5));
    }

    @Test
    void listWorkspacePolicies_pageSizeAboveMax_returns422() throws Exception {
        MockHttpServletResponse response = call(mvc(true),
                get(BASE + "/workspace-quota/policies").param("page_size", "201"));
        assertThat(response.getStatus()).isEqualTo(422);
    }

    @Test
    void createWorkspacePolicy_defaults_passedToServiceWithActor() throws Exception {
        // Given
        when(workspaceSvc.create(anyString(), anyString(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                anyLong(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(), any(),
                any())).thenReturn(mapOf("policy_id", "new"));

        // When
        MockHttpServletResponse response = send(mvc(true), post(BASE + "/workspace-quota/policies"),
                mapOf("policy_name", "n", "limit_bytes", 10, "match_expr", List.of()));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(body(response).get("data")).isEqualTo(Map.of("policy_id", "new"));
        verify(workspaceSvc).create("c1", "n", null, List.of(), 0, 10L, 80, 100, null, "u1");
    }

    @Test
    void createWorkspacePolicy_limitAboveSafeMaxOrExtraField_returns422() throws Exception {
        // Given
        MockMvc mvc = mvc(true);

        // When
        MockHttpServletResponse tooLarge = send(mvc, post(BASE + "/workspace-quota/policies"),
                mapOf("policy_name", "n", "limit_bytes", CommonSchemas.QUOTA_MAX_BYTES + 1));
        MockHttpServletResponse atMax = send(mvc, post(BASE + "/workspace-quota/policies"),
                mapOf("policy_name", "n", "limit_bytes", CommonSchemas.QUOTA_MAX_BYTES));
        MockHttpServletResponse patchTooLarge = send(mvc, patch(BASE + "/workspace-quota/policies/p1"),
                mapOf("limit_bytes", CommonSchemas.QUOTA_MAX_BYTES + 1));

        // Then
        assertThat(tooLarge.getStatus()).isEqualTo(422);
        assertThat(atMax.getStatus()).isEqualTo(200);
        assertThat(patchTooLarge.getStatus()).isEqualTo(422);
    }

    @Test
    void createWorkspacePolicy_serviceValueError_returns400WithMessage() throws Exception {
        // Given
        when(workspaceSvc.create(anyString(), anyString(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                anyLong(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(), any(),
                any())).thenThrow(new IllegalArgumentException("hard_percent must be greater than soft_percent"));

        // When
        MockHttpServletResponse response = send(mvc(true), post(BASE + "/workspace-quota/policies"),
                mapOf("policy_name", "n", "limit_bytes", 1));

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(body(response)).isEqualTo(Map.of("detail", "hard_percent must be greater than soft_percent"));
    }

    @Test
    void patchWorkspacePolicy_emptyOrNullFields_return400() throws Exception {
        // Given
        MockMvc mvc = mvc(true);
        String url = BASE + "/workspace-quota/policies/p1";

        // When / Then
        assertThat(body(send(mvc, patch(url), Map.of())))
                .isEqualTo(Map.of("detail", "at least one field is required"));
        for (String field : List.of("match_expr", "policy_name", "soft_percent", "hard_percent")) {
            MockHttpServletResponse response = send(mvc, patch(url), mapOf(field, null));
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(body(response)).isEqualTo(Map.of("detail", field + " cannot be null"));
        }
        verify(workspaceSvc, never()).update(anyString(), anyMap(), any(), any());
    }

    @Test
    void patchWorkspacePolicy_changes_onlySetFieldsForwarded() throws Exception {
        // Given
        when(workspaceSvc.update(eq("p1"), anyMap(), eq("u1"), eq("c1")))
                .thenReturn(Optional.of(mapOf("policy_id", "p1")))
                .thenReturn(Optional.empty());
        MockMvc mvc = mvc(true);

        // When
        MockHttpServletResponse ok = send(mvc, patch(BASE + "/workspace-quota/policies/p1"),
                mapOf("enabled", null, "policy_desc", "d"));
        MockHttpServletResponse missing = send(mvc, patch(BASE + "/workspace-quota/policies/p1"),
                mapOf("enabled", true));

        // Then
        assertThat(ok.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> changes = ArgumentCaptor.forClass(Map.class);
        verify(workspaceSvc, org.mockito.Mockito.times(2)).update(eq("p1"), changes.capture(), eq("u1"), eq("c1"));
        assertThat(changes.getAllValues().get(0)).isEqualTo(mapOf("policy_desc", "d", "enabled", null));
        assertThat(missing.getStatus()).isEqualTo(404);
        assertThat(body(missing)).isEqualTo(Map.of("detail", "workspace quota policy not found"));
    }

    @Test
    void deleteWorkspacePolicy_errors_mapNotFoundTo404AndOthersTo400() throws Exception {
        // Given
        MockMvc mvc = mvc(true);
        doThrow(new IllegalArgumentException("workspace quota policy not found"))
                .when(workspaceSvc).delete("missing", "c1");
        doThrow(new IllegalArgumentException("failed to sync to gateway: down"))
                .when(workspaceSvc).delete("p2", "c1");

        // When
        MockHttpServletResponse ok = call(mvc, delete(BASE + "/workspace-quota/policies/p1"));
        MockHttpServletResponse missing = call(mvc, delete(BASE + "/workspace-quota/policies/missing"));
        MockHttpServletResponse failed = call(mvc, delete(BASE + "/workspace-quota/policies/p2"));

        // Then
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(body(ok)).isEqualTo(mapOf("code", 200, "message", "success", "data", null));
        assertThat(missing.getStatus()).isEqualTo(404);
        assertThat(body(missing)).isEqualTo(Map.of("detail", "workspace quota policy not found"));
        assertThat(failed.getStatus()).isEqualTo(400);
        assertThat(body(failed)).isEqualTo(Map.of("detail", "failed to sync to gateway: down"));
    }

    @Test
    void effective_noMatchOrMissingParam_returns404Or422() throws Exception {
        // Given
        MockMvc mvc = mvc(true);
        when(workspaceSvc.effective("c1", "u", "g", "b")).thenReturn(Optional.empty());
        when(workspaceSvc.effective("c1", "u", "g", "b2")).thenReturn(Optional.of(mapOf("limit_bytes", 5)));

        // When
        MockHttpServletResponse none = call(mvc, get(BASE + "/workspace-quota/effective")
                .param("user_id", "u").param("group_id", "g").param("bot_id", "b"));
        MockHttpServletResponse found = call(mvc, get(BASE + "/workspace-quota/effective")
                .param("user_id", "u").param("group_id", "g").param("bot_id", "b2"));
        MockHttpServletResponse invalid = call(mvc, get(BASE + "/workspace-quota/effective")
                .param("user_id", "u").param("group_id", ""));

        // Then
        assertThat(none.getStatus()).isEqualTo(404);
        assertThat(body(none)).isEqualTo(Map.of("detail", "no matching workspace quota policy"));
        assertThat(body(found).get("data")).isEqualTo(Map.of("limit_bytes", 5));
        assertThat(invalid.getStatus()).isEqualTo(422);
    }

    @Test
    void listWorkspaceUsage_valueError_returns400() throws Exception {
        // Given
        when(usageSvc.listUsage(eq("c1"), any(), eq("u1")))
                .thenThrow(new IllegalArgumentException("status must be ok, warn, or block"));

        // When
        MockHttpServletResponse response = call(mvc(true), get(BASE + "/workspace-quota/usage")
                .param("status", "bad").param("group_id", "g"));

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(body(response)).isEqualTo(Map.of("detail", "status must be ok, warn, or block"));
        ArgumentCaptor<WorkspaceQuotaUsageListQuery> query = ArgumentCaptor.forClass(
                WorkspaceQuotaUsageListQuery.class);
        verify(usageSvc).listUsage(eq("c1"), query.capture(), eq("u1"));
        assertThat(query.getValue().groupId()).isEqualTo("g");
        assertThat(query.getValue().pageSize()).isEqualTo(20);
    }

    // ------------------------------------------------------------------ team quota / swarmflow

    @Test
    void teamQuotaRoutes_featureSwitchOff_stillServed() throws Exception {
        // Given
        when(teamSvc.listPolicies("c1")).thenReturn(mapOf("items", List.of(), "total", 0));
        when(teamSvc.listUsage("c1")).thenReturn(mapOf("items", List.of(), "count", 0));

        // When
        MockMvc mvc = mvc(false);
        MockHttpServletResponse policies = call(mvc, get(BASE + "/team-quota/policies"));
        MockHttpServletResponse usage = call(mvc, get(BASE + "/team-quota/usage"));

        // Then
        assertThat(policies.getStatus()).isEqualTo(200);
        assertThat(body(usage).get("data")).isEqualTo(mapOf("items", List.of(), "count", 0));
    }

    @Test
    void upsertTeamQuotaPolicy_defaults_passedToService() throws Exception {
        // Given
        when(teamSvc.upsert(anyString(), any(), anyString(), any(), any(), anyLong(), anyLong(), anyLong(),
                anyLong(), org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(mapOf("policy_id", "p"));

        // When
        MockHttpServletResponse response = send(mvc(true), put(BASE + "/team-quota/policy"), Map.of());

        // Then
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        verify(teamSvc).upsert("c1", null, "team-quota", null, null, 0L, 5L, 5L, 0L, true, "u1");
    }

    @Test
    void upsertTeamQuotaPolicy_outOfRangeBody_returns422() throws Exception {
        MockHttpServletResponse response = send(mvc(true), put(BASE + "/team-quota/policy"),
                mapOf("max_teams_per_user", 0));
        assertThat(response.getStatus()).isEqualTo(422);
    }

    @Test
    void deleteTeamQuotaPolicy_policyNotFoundIs404_otherErrorsAre400() throws Exception {
        // Given
        MockMvc mvc = mvc(true);
        doThrow(new IllegalArgumentException("policy not found")).when(teamSvc).delete("missing", "c1");
        doThrow(new IllegalArgumentException("failed to sync to gateway: policy not found"))
                .when(teamSvc).delete("p2", "c1");

        // When
        MockHttpServletResponse ok = call(mvc, delete(BASE + "/team-quota/policies/p1"));
        MockHttpServletResponse missing = call(mvc, delete(BASE + "/team-quota/policies/missing"));
        MockHttpServletResponse failed = call(mvc, delete(BASE + "/team-quota/policies/p2"));

        // Then: the team router compares the whole message, unlike the workspace router
        assertThat(body(ok)).isEqualTo(mapOf("code", 200, "message", "success", "data", Map.of("ok", true)));
        assertThat(missing.getStatus()).isEqualTo(404);
        assertThat(failed.getStatus()).isEqualTo(400);
    }

    @Test
    void upsertTeamSwarmflowPolicy_legacyNullCaps_dumpedWithDefaults() throws Exception {
        // Given
        when(swarmflowSvc.upsert(anyString(), any(), anyString(), any(), any(), anyLong(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(mapOf("policy_id", "p"));
        Map<String, Object> flow = mapOf("allowed", true, "default_enabled", false, "max_workflows", 16,
                "agents_per_run", null, "max_agents_total", null, "swarmflow_budget", null);

        // When
        MockHttpServletResponse response = send(mvc(true), put(BASE + "/team-swarmflow/policy"),
                mapOf("policy_name", "team-swarmflow", "policy_desc", null, "match_expr", List.of(), "priority", 0,
                        "swarmflow", flow, "enabled", true));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dumped = ArgumentCaptor.forClass(Map.class);
        verify(swarmflowSvc).upsert(eq("c1"), isNull(), eq("team-swarmflow"), isNull(), eq(List.of()), eq(0L),
                dumped.capture(), eq(true), eq("u1"));
        assertThat(dumped.getValue()).isEqualTo(mapOf("allowed", true, "default_enabled", false,
                "max_workflows", 16, "agents_per_run", 8, "max_agents_total", 32, "swarmflow_budget", null));
    }

    @Test
    void upsertTeamSwarmflowPolicy_noSwarmflowOrValueError_handled() throws Exception {
        // Given
        when(swarmflowSvc.upsert(anyString(), any(), anyString(), any(), any(), anyLong(), isNull(),
                org.mockito.ArgumentMatchers.anyBoolean(), any()))
                .thenThrow(new IllegalArgumentException("policy does not belong to this cluster"));

        // When
        MockHttpServletResponse response = send(mvc(true), put(BASE + "/team-swarmflow/policy"),
                mapOf("policy_id", "p1"));
        MockHttpServletResponse invalid = send(mvc(true), put(BASE + "/team-swarmflow/policy"),
                mapOf("swarmflow", mapOf("agents_per_run", 0)));

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(body(response)).isEqualTo(Map.of("detail", "policy does not belong to this cluster"));
        assertThat(invalid.getStatus()).isEqualTo(422);
    }

    @Test
    void upsertTeamSwarmflowPolicy_missingAgentCaps_dumpedWithDefaults() throws Exception {
        // Given: port of test_upsert_body_fills_default_agent_caps (missing caps fall back to 8/32)
        when(swarmflowSvc.upsert(anyString(), any(), anyString(), any(), any(), anyLong(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(mapOf("policy_id", "p"));

        // When
        MockHttpServletResponse response = send(mvc(true), put(BASE + "/team-swarmflow/policy"),
                mapOf("swarmflow", mapOf("max_workflows", 8)));

        // Then: the token budget stays optional (null keeps the deployment default)
        assertThat(response.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dumped = ArgumentCaptor.forClass(Map.class);
        verify(swarmflowSvc).upsert(eq("c1"), isNull(), eq("team-swarmflow"), isNull(), isNull(), eq(0L),
                dumped.capture(), eq(true), eq("u1"));
        assertThat(dumped.getValue()).isEqualTo(mapOf("allowed", true, "default_enabled", false,
                "max_workflows", 8, "agents_per_run", 8, "max_agents_total", 32, "swarmflow_budget", null));
    }

    @ParameterizedTest
    @CsvSource({"8,32", "32,32", "1,100000", "10000,100000"})
    void upsertTeamSwarmflowPolicy_independentBounds_areAccepted(int agentsPerRun, int maxAgentsTotal)
            throws Exception {
        // Given: port of test_upsert_body_accepts_independent_bounds (the schema checks each bound alone)
        when(swarmflowSvc.upsert(anyString(), any(), anyString(), any(), any(), anyLong(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(mapOf("policy_id", "p"));

        // When
        MockHttpServletResponse response = send(mvc(true), put(BASE + "/team-swarmflow/policy"),
                mapOf("swarmflow", mapOf("agents_per_run", agentsPerRun, "max_agents_total", maxAgentsTotal)));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dumped = ArgumentCaptor.forClass(Map.class);
        verify(swarmflowSvc).upsert(eq("c1"), isNull(), eq("team-swarmflow"), isNull(), isNull(), eq(0L),
                dumped.capture(), eq(true), eq("u1"));
        assertThat(dumped.getValue()).containsEntry("agents_per_run", agentsPerRun)
                .containsEntry("max_agents_total", maxAgentsTotal);
    }

    @Test
    void upsertTeamSwarmflowPolicy_budgetInt32Max_acceptedAndAboveReturns422() throws Exception {
        // Given: port of test_upsert_body_budget_allows_int32_max
        when(swarmflowSvc.upsert(anyString(), any(), anyString(), any(), any(), anyLong(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(mapOf("policy_id", "p"));
        MockMvc mvc = mvc(true);

        // When
        MockHttpServletResponse atMax = send(mvc, put(BASE + "/team-swarmflow/policy"),
                mapOf("swarmflow", mapOf("swarmflow_budget", CommonSchemas.INT32_MAX)));
        MockHttpServletResponse aboveMax = send(mvc, put(BASE + "/team-swarmflow/policy"),
                mapOf("swarmflow", mapOf("swarmflow_budget", CommonSchemas.INT32_MAX + 1)));

        // Then
        assertThat(atMax.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dumped = ArgumentCaptor.forClass(Map.class);
        verify(swarmflowSvc).upsert(eq("c1"), isNull(), eq("team-swarmflow"), isNull(), isNull(), eq(0L),
                dumped.capture(), eq(true), eq("u1"));
        assertThat(((Number) dumped.getValue().get("swarmflow_budget")).longValue())
                .isEqualTo(CommonSchemas.INT32_MAX);
        assertThat(aboveMax.getStatus()).isEqualTo(422);
    }

    @ParameterizedTest
    @ValueSource(strings = {"agents_per_run", "max_agents_total", "swarmflow_budget"})
    void upsertTeamSwarmflowPolicy_nonPositiveCap_returns422(String field) throws Exception {
        // Given: port of test_upsert_body_still_rejects_non_positive_caps
        MockMvc mvc = mvc(true);

        for (int bad : new int[] {0, -1}) {
            // When
            MockHttpServletResponse response = send(mvc, put(BASE + "/team-swarmflow/policy"),
                    mapOf("swarmflow", mapOf(field, bad)));

            // Then
            assertThat(response.getStatus()).isEqualTo(422);
        }
        verify(swarmflowSvc, never()).upsert(anyString(), any(), anyString(), any(), any(), anyLong(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    @Test
    void deleteTeamSwarmflowPolicy_anyValueError_returns400() throws Exception {
        // Given
        doThrow(new IllegalArgumentException("policy not found")).when(swarmflowSvc).delete("p1", "c1");

        // When
        MockHttpServletResponse response = call(mvc(true), delete(BASE + "/team-swarmflow/policies/p1"));

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(body(response)).isEqualTo(Map.of("detail", "policy not found"));
    }
}
