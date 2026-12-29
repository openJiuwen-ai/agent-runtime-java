/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.openjiuwen.manager.server.core.instanceresource.InstanceAgentResourceService;
import com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceService;
import com.openjiuwen.manager.server.infrastructure.ClusterId;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Port of the instance resource HTTP contract of manager_server/routers/instance_resource_routers.py (status codes,
 * error mapping and response envelopes that the Python {@code manager_api} harness exercises), with the services
 * mocked.
 *
 * @since 2026-12-18
 */
class InstanceResourceRoutersTest {
    private static final String BASE = "/api/v1/instances/jid-1";

    private AuthGuards authGuards;

    private ClusterId clusterIds;

    private DbHandler handler;

    private InstanceAgentResourceService agentResources;

    private InstanceServiceResourceService serviceResources;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        authGuards = mock(AuthGuards.class);
        clusterIds = mock(ClusterId.class);
        handler = mock(DbHandler.class);
        agentResources = mock(InstanceAgentResourceService.class);
        serviceResources = mock(InstanceServiceResourceService.class);
        CurrentUser admin = new CurrentUser("manager", "admin", true, List.of(), "admin");
        when(authGuards.getCurrentUser(any())).thenReturn(admin);
        when(authGuards.requireManagerSurface(admin)).thenReturn(admin);
        when(authGuards.requireAdmin(admin)).thenReturn(admin);
        when(clusterIds.validateClusterId(handler, "jid-1")).thenReturn("jid-1");
        when(clusterIds.validateClusterId(handler, "nope"))
                .thenThrow(new IllegalArgumentException("unknown cluster_id='nope'"));

        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        // @Validated on the controller: Spring Boot proxies it with method validation; mirror that here.
        ProxyFactory proxy = new ProxyFactory(new InstanceResourceRouters(authGuards, handler, clusterIds,
                agentResources, serviceResources));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new MethodValidationInterceptor((jakarta.validation.Validator) validator));
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy())
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setValidator(validator)
                .build();
    }

    private static String agentBody() {
        return "{\"ref_template_id\":\"tpl-1\",\"match_exprs\":[\"user_id == 'u1'\"],\"resource_name\":\"agent\"}";
    }

    private static String serviceBody() {
        return "{\"ref_template_id\":\"svc-1\",\"match_exprs\":[\"bot_id == 'b1'\"],\"resource_name\":\"rt\","
                + "\"priority\":5}";
    }

    @Test
    void listAgentResources_validQuery_returnsSuccessEnvelope() throws Exception {
        // Given
        when(agentResources.listInstanceAgentResources("jid-1", 2, 5, "kw", true, "template_name", "desc"))
                .thenReturn(Map.of("items", List.of(), "total", 0, "page", 2, "page_size", 5));

        // When / Then
        mvc.perform(get(BASE + "/agent-resources").param("page", "2").param("page_size", "5").param("search", "kw")
                        .param("enabled", "true").param("sort_by", "template_name").param("sort_order", "desc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.page_size").value(5));
    }

    @Test
    void listServiceResources_defaults_passesPythonDefaults() throws Exception {
        // Given
        when(serviceResources.listInstanceResources("jid-1", 1, 20, null, null, null, null))
                .thenReturn(Map.of("items", List.of(), "total", 0, "page", 1, "page_size", 20));

        // When / Then
        mvc.perform(get(BASE + "/service-resources"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(1));
    }

    @Test
    void listAgentResources_pageSizeAboveLimit_returns422() throws Exception {
        // Given / When / Then
        mvc.perform(get(BASE + "/agent-resources").param("page_size", "201"))
                .andExpect(status().isUnprocessableContent());
        verify(agentResources, never()).listInstanceAgentResources(anyString(), anyInt(), anyInt(), any(), any(),
                any(), any());
    }

    @Test
    void listAgentResources_unknownCluster_returns404Detail() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/instances/nope/agent-resources"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("unknown cluster_id='nope'"));
    }

    @Test
    void createAgentResource_valid_returnsItems() throws Exception {
        // Given
        when(agentResources.createResource(eq("jid-1"), eq("tpl-1"), anyList(), isNull(), eq("agent"), isNull(),
                isNull(), eq(true), isNull(), isNull()))
                .thenReturn(List.of(Map.of("resource_id", "r1")));

        // When / Then
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON).content(agentBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].resource_id").value("r1"));
    }

    @Test
    void createAgentResource_valueError_returns400Detail() throws Exception {
        // Given
        when(agentResources.createResource(anyString(), anyString(), anyList(), any(), any(), any(), any(),
                anyBoolean(), any(), any()))
                .thenThrow(new IllegalArgumentException("agent_template not found: tpl-1"));

        // When / Then
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON).content(agentBody()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("agent_template not found: tpl-1"));
    }

    @Test
    void createAgentResource_appError_isRenderedByGlobalHandler() throws Exception {
        // Given
        when(agentResources.createResource(anyString(), anyString(), anyList(), any(), any(), any(), any(),
                anyBoolean(), any(), any()))
                .thenThrow(new AppError(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, 409, Map.of("resource_id", "r1")));

        // When / Then
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON).content(agentBody()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail.code").value("resource_id_already_exists"))
                .andExpect(jsonPath("$.detail.resource_id").value("r1"));
    }

    @Test
    void createAgentResource_missingName_returns422() throws Exception {
        // Given / When / Then
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref_template_id\":\"tpl-1\",\"match_exprs\":[\"user_id == 'u1'\"]}"))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void createAgentResource_notAdmin_guardWinsOverBodyValidation() throws Exception {
        // Given the admin guard rejects the caller
        when(authGuards.getCurrentUser(any())).thenThrow(new HttpException(403, "admin required"));

        // When / Then an invalid body still yields 403, as the FastAPI router dependency runs first
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("admin required"));
    }

    @Test
    void updateAgentResource_lookupError_returns404() throws Exception {
        // Given
        when(agentResources.updateResource(anyString(), anyString(), anyList(), any(), any(), any(), any(),
                anyBoolean(), any(), any()))
                .thenThrow(new NoSuchElementException("instance agent resource not found: r9"));

        // When / Then
        mvc.perform(patch(BASE + "/agent-resources/r9").contentType(MediaType.APPLICATION_JSON).content(agentBody()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("instance agent resource not found: r9"));
    }

    @Test
    void removeAgentResource_missing_returnsAppError404() throws Exception {
        // Given
        when(agentResources.removeResource("jid-1", "r9")).thenReturn(false);

        // When / Then
        mvc.perform(delete(BASE + "/agent-resources/r9"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail.code").value("instance_agent_resource_not_found"))
                .andExpect(jsonPath("$.detail.resource_id").value("r9"));
    }

    @Test
    void removeAgentResource_existing_returnsRemoved() throws Exception {
        // Given
        when(agentResources.removeResource("jid-1", "r1")).thenReturn(true);

        // When / Then
        mvc.perform(delete(BASE + "/agent-resources/r1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed").value(true));
    }

    @Test
    void createServiceResource_valid_passesPriorityAndNullGrantedBy() throws Exception {
        // Given
        when(serviceResources.createResource(eq("jid-1"), eq("svc-1"), anyList(), isNull(), eq("rt"), isNull(),
                eq(5), isNull(), eq(true), isNull(), isNull()))
                .thenReturn(List.of(Map.of("resource_id", "s1", "priority", 5)));

        // When / Then
        mvc.perform(post(BASE + "/service-resources").contentType(MediaType.APPLICATION_JSON).content(serviceBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].priority").value(5));
    }

    @Test
    void updateServiceResource_syncFailure_returns400() throws Exception {
        // Given
        when(serviceResources.updateResource(anyString(), anyString(), anyList(), any(), any(), any(), anyInt(),
                any(), anyBoolean(), any(), any()))
                .thenThrow(new IllegalArgumentException("failed to sync to runtime: boom"));

        // When / Then
        mvc.perform(patch(BASE + "/service-resources/s1").contentType(MediaType.APPLICATION_JSON)
                        .content(serviceBody()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("failed to sync to runtime: boom"));
    }

    @Test
    void removeServiceResource_syncFailureOrMissing_mapsErrors() throws Exception {
        // Given
        when(serviceResources.removeResource("jid-1", "bad")).thenThrow(
                new IllegalArgumentException("failed to sync to runtime: down"));
        when(serviceResources.removeResource("jid-1", "gone")).thenReturn(false);

        // When / Then
        mvc.perform(delete(BASE + "/service-resources/bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("failed to sync to runtime: down"));
        mvc.perform(delete(BASE + "/service-resources/gone"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail.code").value("instance_service_resource_not_found"));
    }

    // ------------------------------------------------------------------ request body wiring
    // Port of tests/unit_tests/manager/test_resource_id.py::test_create_body_optional_resource_id_wiring and
    // test_int32_field_bounds.py::test_service_resource_priority_rejects_out_of_range, checked over HTTP.

    @Test
    void createAgentResource_optionalResourceId_normalizedOrRejected() throws Exception {
        // Given
        when(agentResources.createResource(anyString(), anyString(), anyList(), any(), any(), any(), any(),
                anyBoolean(), any(), any())).thenReturn(List.of());
        String prefix = "{\"ref_template_id\":\"tpl-1\",\"match_exprs\":[[]],\"resource_name\":\"n\"";

        // When omitted / blank / valid (with surrounding spaces) / invalid
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON).content(prefix + "}"))
                .andExpect(status().isOk());
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON)
                        .content(prefix + ",\"resource_id\":\"  \"}"))
                .andExpect(status().isOk());
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON)
                        .content(prefix + ",\"resource_id\":\" runtime-_01 \"}"))
                .andExpect(status().isOk());
        mvc.perform(post(BASE + "/agent-resources").contentType(MediaType.APPLICATION_JSON)
                        .content(prefix + ",\"resource_id\":\"a/b\"}"))
                .andExpect(status().isUnprocessableContent());

        // Then omitted and blank ids reach the service as null, the valid one stripped; "a/b" never does
        verify(agentResources, org.mockito.Mockito.times(2)).createResource(eq("jid-1"), eq("tpl-1"), anyList(),
                isNull(), eq("n"), isNull(), isNull(), eq(true), isNull(), isNull());
        verify(agentResources).createResource(eq("jid-1"), eq("tpl-1"), anyList(), eq("runtime-_01"), eq("n"),
                isNull(), isNull(), eq(true), isNull(), isNull());
        verify(agentResources, never()).createResource(anyString(), anyString(), anyList(), eq("a/b"), any(),
                any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void serviceResourceBody_priorityOutsideInt32_returns422() throws Exception {
        // Given
        when(serviceResources.createResource(anyString(), anyString(), anyList(), any(), any(), any(), anyInt(),
                any(), anyBoolean(), any(), any())).thenReturn(List.of());
        String create = "{\"ref_template_id\":\"tpl-1\",\"match_exprs\":[\"group_id == 'g1'\"],"
                + "\"resource_name\":\"r\",\"priority\":";
        String update = "{\"match_exprs\":[\"group_id == 'g1'\"],\"resource_name\":\"r\",\"priority\":";

        // When / Then: 10**19 and INT32_MAX + 1 are rejected, INT32_MIN is accepted and passed through
        mvc.perform(post(BASE + "/service-resources").contentType(MediaType.APPLICATION_JSON)
                        .content(create + "10000000000000000000}"))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(patch(BASE + "/service-resources/r1").contentType(MediaType.APPLICATION_JSON)
                        .content(update + "2147483648}"))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(post(BASE + "/service-resources").contentType(MediaType.APPLICATION_JSON)
                        .content(create + "-2147483648}"))
                .andExpect(status().isOk());
        verify(serviceResources).createResource(eq("jid-1"), eq("tpl-1"), anyList(), isNull(), eq("r"), isNull(),
                eq(Integer.MIN_VALUE), isNull(), eq(true), isNull(), isNull());
        verify(serviceResources, never()).updateResource(anyString(), anyString(), anyList(), any(), any(), any(),
                anyInt(), any(), anyBoolean(), any(), any());
    }
}
