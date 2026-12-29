/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.openjiuwen.manager.server.core.agentdefinition.AgentDefinitionService;
import com.openjiuwen.manager.server.core.agentdefinition.Service;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.models.AgentDefinitionModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Port of tests/unit_tests/manager/test_agent_definition.py (HTTP status code case).
 *
 * <p>The Python fixture overrides {@code require_admin}; here the guard bean is a mock that admits every request,
 * except in the guard test, which checks the guard runs before the body is validated.
 *
 * @since 2026-12-18
 */
class AgentDefinitionRoutersTest {
    private static final String BASE = "/api/v1/agent-definitions/";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private AuthGuards authGuards;

    private MockMvc mvc;

    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("manager_ut.db").toString());
        handler.connect();
        handler.initTable(TemplateModels.AGENT_TEMPLATE_TABLE_DEF);
        handler.initTable(TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        handler.initTable(AgentDefinitionModels.AGENT_DEFINITION_TABLE_DEF);
        authGuards = mock(AuthGuards.class);
        CurrentUser admin = new CurrentUser("manager", "admin", true, List.of(), null);
        when(authGuards.getCurrentUser(nullable(String.class))).thenReturn(admin);
        when(authGuards.requireManagerSurface(any())).thenReturn(admin);
        when(authGuards.requireAdmin(any())).thenReturn(admin);
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        AgentDefinitionRouters controller = new AgentDefinitionRouters(authGuards,
                new AgentDefinitionService(handler, new Service(handler)));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private void seed(String table, String templateId, String name) {
        OffsetDateTime now = Utils.utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", name);
        row.put("enabled", true);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(table, row);
    }

    private MockHttpServletResponse perform(RequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse postJson(Object body) throws Exception {
        return perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return mapper.readTree(response.getContentAsByteArray());
    }

    private static Map<String, Object> createBody(String cfg, String rt, String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_template_id", cfg);
        body.put("runtime_template_id", rt);
        body.put("agent_name", name);
        return body;
    }

    @Test
    void agentDefinitions_createRenameDelete_returnPythonStatusCodes() throws Exception {
        // Given
        String cfg = UUID.randomUUID().toString();
        String rt = UUID.randomUUID().toString();
        seed("agent_template", cfg, "Cfg A");
        seed("service_config_template", rt, "Rt A");

        // When / Then: a blank name fails validation after stripping
        assertThat(postJson(createBody(cfg, rt, "   ")).getStatus()).isEqualTo(422);

        MockHttpServletResponse created = postJson(createBody(cfg, rt, " Sales "));
        assertThat(created.getStatus()).isEqualTo(200);
        JsonNode createdData = json(created).get("data");
        assertThat(createdData.get("agent_name").asText()).isEqualTo("Sales");
        assertThat(createdData.get("agent_config_template_name").asText()).isEqualTo("Cfg A");
        String agentId = createdData.get("agent_id").asText();

        MockHttpServletResponse duplicate = postJson(createBody(cfg, rt, "Other"));
        assertThat(duplicate.getStatus()).isEqualTo(409);
        assertThat(json(duplicate).get("detail").get("code").asText()).isEqualTo("agent_id_duplicated");
        assertThat(json(duplicate).get("detail").get("message").asText())
                .isEqualTo("an agent template already exists for this template pair");

        MockHttpServletResponse renamed = perform(patch(BASE + agentId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"agent_name\": \"Sales Renamed\"}"));
        assertThat(renamed.getStatus()).isEqualTo(200);
        assertThat(json(renamed).get("data").get("agent_name").asText()).isEqualTo("Sales Renamed");

        MockHttpServletResponse missing = perform(patch(BASE + "missing").contentType(MediaType.APPLICATION_JSON)
                .content("{\"agent_name\": \"X\"}"));
        assertThat(missing.getStatus()).isEqualTo(404);
        assertThat(json(missing).get("detail").asText()).isEqualTo("agent definition not found");

        MockHttpServletResponse deleted = perform(delete(BASE + agentId));
        assertThat(deleted.getStatus()).isEqualTo(200);
        assertThat(json(deleted).get("data").get("deleted").asBoolean()).isTrue();
        assertThat(json(deleted).get("data").get("agent_id").asText()).isEqualTo(agentId);
        assertThat(perform(delete(BASE + agentId)).getStatus()).isEqualTo(404);
    }

    @Test
    void createAgentDefinition_duplicateNameOrUnavailableTemplate_returnsCodedErrors() throws Exception {
        // Given
        String cfgA = UUID.randomUUID().toString();
        String cfgB = UUID.randomUUID().toString();
        String rt = UUID.randomUUID().toString();
        seed("agent_template", cfgA, "Cfg A");
        seed("agent_template", cfgB, "Cfg B");
        seed("service_config_template", rt, "Rt A");
        assertThat(postJson(createBody(cfgA, rt, "Sales")).getStatus()).isEqualTo(200);

        // When
        MockHttpServletResponse nameTaken = postJson(createBody(cfgB, rt, "SALES"));
        MockHttpServletResponse unavailable = postJson(createBody(UUID.randomUUID().toString(), rt, "Other"));
        MockHttpServletResponse invalidIds = postJson(createBody("not-a-uuid", rt, "Other"));

        // Then
        assertThat(nameTaken.getStatus()).isEqualTo(409);
        assertThat(json(nameTaken).get("detail").get("code").asText()).isEqualTo("agent_name_duplicated");
        assertThat(json(nameTaken).get("detail").get("message").asText()).isEqualTo("SALES");
        assertThat(unavailable.getStatus()).isEqualTo(400);
        assertThat(json(unavailable).get("detail").get("code").asText()).isEqualTo("template_unavailable");
        assertThat(json(unavailable).get("detail").get("message").asText())
                .isEqualTo("agent config template is unavailable");
        assertThat(invalidIds.getStatus()).isEqualTo(400);
        assertThat(json(invalidIds).get("detail").get("message").asText()).isEqualTo("template ids are invalid");
    }

    @Test
    void listAgentDefinitions_defaultQuery_returnsPage() throws Exception {
        // Given
        String cfg = UUID.randomUUID().toString();
        String rt = UUID.randomUUID().toString();
        seed("agent_template", cfg, "Cfg A");
        seed("service_config_template", rt, "Rt A");
        postJson(createBody(cfg, rt, "Sales"));

        // When
        MockHttpServletResponse listed = perform(get(BASE).param("search", "sal").param("page_size", "5"));

        // Then
        assertThat(listed.getStatus()).isEqualTo(200);
        JsonNode body = json(listed);
        assertThat(body.get("code").asInt()).isEqualTo(200);
        assertThat(body.get("message").asText()).isEqualTo("success");
        JsonNode data = body.get("data");
        assertThat(data.get("total").asLong()).isEqualTo(1L);
        assertThat(data.get("page").asInt()).isEqualTo(1);
        assertThat(data.get("page_size").asInt()).isEqualTo(5);
        assertThat(data.get("items").get(0).get("runtime_template_name").asText()).isEqualTo("Rt A");
    }

    @Test
    void listAgentDefinitions_pageSizeAboveLimit_returns422() throws Exception {
        // Given / When
        MockHttpServletResponse listed = perform(get(BASE).param("page_size", "201"));

        // Then
        assertThat(listed.getStatus()).isEqualTo(422);
    }

    @Test
    void createAgentDefinition_guardRejects_returnsGuardStatusBeforeValidation() throws Exception {
        // Given
        when(authGuards.getCurrentUser(nullable(String.class))).thenThrow(new HttpException(401, "unauthorized"));

        // When
        MockHttpServletResponse response = postJson(Map.of());

        // Then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(json(response).get("detail").asText()).isEqualTo("unauthorized");
    }
}
