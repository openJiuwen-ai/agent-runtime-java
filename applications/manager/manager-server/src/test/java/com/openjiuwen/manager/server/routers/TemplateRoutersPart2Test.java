/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static com.openjiuwen.manager.server.routers.TemplateRouterTestHarness.ADMIN_TOKEN;
import static com.openjiuwen.manager.server.routers.TemplateRouterTestHarness.out;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.core.template.A2uiTemplateService;
import com.openjiuwen.manager.server.core.template.AdvancedConfigTemplateService;
import com.openjiuwen.manager.server.core.template.ExecutionGuardTemplateService;
import com.openjiuwen.manager.server.core.template.ExpertPackageTemplateConflict;
import com.openjiuwen.manager.server.core.template.ExpertPackageTemplateService;
import com.openjiuwen.manager.server.core.template.McpTemplateService;
import com.openjiuwen.manager.server.core.template.PermissionsTemplateService;
import com.openjiuwen.manager.server.core.template.ReactTemplateService;
import com.openjiuwen.manager.server.core.template.RecommendationTemplateService;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainerService;
import com.openjiuwen.manager.server.core.template.ServiceConfigTemplateService;
import com.openjiuwen.manager.server.core.template.SourceConfigTemplateService;
import com.openjiuwen.manager.server.core.template.TemplateInUseError;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateOut;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.McpTemplateOut;
import com.openjiuwen.manager.server.schemas.McpTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerUpdateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateUpdateBody;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tests of {@link TemplateRoutersPart2} (second half of manager_server/routers/template_routers.py).
 *
 * <p>Ports the HTTP-level checks of tests/unit_tests/manager/test_template_routers.py for expert package,
 * MCP, service config and container templates, plus the not-found branch of every remaining template kind. The
 * services are mocks (an unstubbed {@code get}/{@code update} answers {@code Optional.empty()}, {@code delete}
 * answers {@code false}); the persistence rules themselves (revision OCC, atomic import, reference counts) are
 * covered by the core/template tests.
 *
 * @since 2026-12-18
 */
class TemplateRoutersPart2Test {
    private static final String BASE = "/api/v1";

    private static final String EXPERT_BODY = "{\"template_name\":\"sales-experts\","
        + "\"description\":\"Hub sales expert and team\",\"packages\":["
        + "{\"kind\":\"agent_template\",\"asset_id\":\"sales-expert\",\"version\":\"1.0.0\"},"
        + "{\"kind\":\"agent_group\",\"asset_id\":\"sales-team\",\"version\":\"2.0.0\"}],\"enabled\":true}";

    private static final String MCP_BODY = "{\"template_name\":\"Demo MCP Server\","
        + "\"description\":\"HTTP MCP for demo tools\",\"mcp_entry\":{\"name\":\"demo-tools\","
        + "\"transport\":\"http\",\"url\":\"http://127.0.0.1:9000/mcp\"},\"enabled\":true,\"data\":{\"demo\":\"m1\"}}";

    private static final String MAIN_CONTAINER = "{\"container_id\":\"c-agentserver\",\"name\":\"agent-server\","
        + "\"image\":\"jiuwenclaw/agent-server:latest\",\"imagePullPolicy\":\"IfNotPresent\","
        + "\"ports\":[{\"name\":\"sse\",\"containerPort\":8080}]}";

    private static final String SERVICE_BODY = "{\"template_name\":\"sales-pool\",\"description\":\"sales pool\","
        + "\"namespace\":\"jiuwenclaw\",\"pod_name\":\"agentserver\",\"sse_path\":\"/api/v1/events/stream\","
        + "\"ready_timeout\":300,\"ready_poll_interval\":2,\"main_container_id\":\"c-agentserver\","
        + "\"sidecar_container_ids\":[],\"min_idle_pods\":2,\"pod_concurrency\":5,\"pod_ttl\":300,"
        + "\"message_timeout\":600,\"scope_concurrency\":3,\"session_ttl\":60,\"enabled\":true,"
        + "\"data\":{\"demo\":\"s1\",\"config_sync\":{\"containers\":[" + MAIN_CONTAINER + "]}}}";

    private static final String CONTAINER_BODY = "{\"template_name\":\"default-agentserver\","
        + "\"description\":\"main container\",\"container_id\":\"c-agentserver\",\"name\":\"agent-server\","
        + "\"image\":\"jiuwenclaw/agent-server:latest\",\"image_pull_policy\":\"IfNotPresent\","
        + "\"ports\":[{\"name\":\"sse\",\"containerPort\":8080}],\"enabled\":true,\"data\":{}}";

    private ExpertPackageTemplateService expertTemplates;

    private McpTemplateService mcpTemplates;

    private SourceConfigTemplateService sourceTemplates;

    private ServiceConfigTemplateService serviceTemplates;

    private ServiceConfigContainerService containerTemplates;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        expertTemplates = mock(ExpertPackageTemplateService.class);
        mcpTemplates = mock(McpTemplateService.class);
        sourceTemplates = mock(SourceConfigTemplateService.class);
        serviceTemplates = mock(ServiceConfigTemplateService.class);
        containerTemplates = mock(ServiceConfigContainerService.class);
        TemplateRoutersPart2 controller = new TemplateRoutersPart2(TemplateRouterTestHarness.adminGuards(),
            new TemplateRouterSupport(TemplateRouterTestHarness.objectMapper()),
            expertTemplates,
            mock(PermissionsTemplateService.class),
            mock(ExecutionGuardTemplateService.class),
            mock(A2uiTemplateService.class),
            mock(RecommendationTemplateService.class),
            mock(AdvancedConfigTemplateService.class),
            mcpTemplates,
            sourceTemplates,
            mock(ReactTemplateService.class),
            serviceTemplates,
            containerTemplates);
        mvc = TemplateRouterTestHarness.mockMvc(controller);
    }

    private static MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
        return request.header("Authorization", ADMIN_TOKEN);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return admin(request).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    // ------------------------------------------------------------------ every kind: guard and not found

    @Test
    void requireAdmin_missingToken_returns401() throws Exception {
        // Given no Authorization header
        // When / Then
        mvc.perform(get(BASE + "/mcp-templates"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.detail").value("unauthorized"));
        verifyNoInteractions(mcpTemplates);
    }

    @ParameterizedTest
    @CsvSource({
        "/expert-package-templates, expert package template not found",
        "/permissions-templates, permissions template not found",
        "/execution-guard-templates, execution guard template not found",
        "/a2ui-templates, a2ui template not found",
        "/recommendation-templates, recommendation template not found",
        "/advanced-config-templates, advanced config template not found",
        "/mcp-templates, mcp template not found",
        "/source-config-templates, source config template not found",
        "/react-templates, react template not found",
        "/service-config-templates, service config template not found",
        "/container-templates, container template not found",
    })
    void templateKinds_missingTemplate_return404WithKindMessage(String path, String message) throws Exception {
        // Given the services know no template "gone"
        // When / Then
        mvc.perform(admin(get(BASE + path + "/gone")))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\":\"" + message + "\"}", true));
        mvc.perform(json(patch(BASE + path + "/gone"), "{\"description\":\"changed\"}"))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\":\"" + message + "\"}", true));
        mvc.perform(admin(delete(BASE + path + "/gone")))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\":\"" + message + "\"}", true));
    }

    @ParameterizedTest
    @CsvSource({
        "/expert-package-templates",
        "/permissions-templates",
        "/execution-guard-templates",
        "/a2ui-templates",
        "/recommendation-templates",
        "/advanced-config-templates",
        "/mcp-templates",
        "/source-config-templates",
        "/react-templates",
        "/service-config-templates",
        "/container-templates",
    })
    void templateKinds_listPageSizeAbove200_returns422(String path) throws Exception {
        // Given page_size le=200 on every list query
        // When / Then
        mvc.perform(admin(get(BASE + path).param("page_size", "201")))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail[0].type").value("less_than_equal"))
            .andExpect(jsonPath("$.detail[0].loc[0]").value("query"))
            .andExpect(jsonPath("$.detail[0].loc[1]").value("page_size"));
    }

    // ------------------------------------------------------------------ expert package templates

    @Test
    void expertPackageTemplate_staleRevision_returns409StaleTemplate() throws Exception {
        // Given (test_expert_package_template_revision_occ_returns_409)
        when(expertTemplates.update(eq("x-1"), any(ExpertPackageTemplateUpdateBody.class)))
            .thenThrow(new ExpertPackageTemplateConflict("template was changed by someone else"));

        // When / Then
        mvc.perform(json(patch(BASE + "/expert-package-templates/x-1"),
                "{\"packages\":[{\"kind\":\"agent_template\",\"asset_id\":\"sales-expert\",\"version\":\"1.0.0\"}],"
                    + "\"expected_revision\":0}"))
            .andExpect(status().isConflict())
            .andExpect(content().json("{\"detail\":{\"code\":\"stale_template\","
                + "\"message\":\"template was changed by someone else\"}}", true));
    }

    @Test
    void expertPackageTemplate_crudLifecycle_returnsEnvelopeAndFinally404() throws Exception {
        // Given (test_template_crud_lifecycle for /expert-package-templates)
        ExpertPackageTemplateOut created = out(ExpertPackageTemplateOut.class, "x-1");
        when(created.templateName()).thenReturn("sales-experts");
        when(created.revision()).thenReturn(0);
        ExpertPackageTemplateOut toggled = out(ExpertPackageTemplateOut.class, "x-1");
        when(toggled.enabled()).thenReturn(false);
        when(toggled.revision()).thenReturn(1);
        when(expertTemplates.create(any())).thenReturn(created);
        when(expertTemplates.get("x-1")).thenReturn(Optional.of(created), Optional.empty());
        when(expertTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(created), "total", 1));
        when(expertTemplates.update(eq("x-1"), any(ExpertPackageTemplateUpdateBody.class)))
            .thenReturn(Optional.of(toggled));
        when(expertTemplates.delete("x-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/expert-package-templates"), EXPERT_BODY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("x-1"))
            .andExpect(jsonPath("$.data.template_name").value("sales-experts"))
            .andExpect(jsonPath("$.data.revision").value(0));
        mvc.perform(admin(get(BASE + "/expert-package-templates/x-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("x-1"));
        mvc.perform(admin(get(BASE + "/expert-package-templates").param("page", "1").param("page_size", "50")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].template_id").value("x-1"));
        mvc.perform(json(patch(BASE + "/expert-package-templates/x-1"), "{\"enabled\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.enabled").value(false))
            .andExpect(jsonPath("$.data.revision").value(1));
        mvc.perform(admin(delete(BASE + "/expert-package-templates/x-1")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\","
                + "\"data\":{\"deleted\":true,\"template_id\":\"x-1\"}}", true));
        mvc.perform(admin(get(BASE + "/expert-package-templates/x-1")))
            .andExpect(status().isNotFound());
    }

    @Test
    void createExpertPackageTemplate_hiddenHubAsset_returns422() throws Exception {
        // Given (test_expert_package_template_rejects_hidden_hub_asset): rejected by the body model
        // When / Then
        mvc.perform(json(post(BASE + "/expert-package-templates"),
                "{\"template_name\":\"hidden-expert\",\"packages\":[{\"kind\":\"agent_template\","
                    + "\"asset_id\":\"794db1bfe8884d6897d62d3584894a59\"}]}"))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(content().string(containsString("hidden hub asset")));
        verifyNoInteractions(expertTemplates);
    }

    @Test
    void createExpertPackageTemplate_valueError_returns400() throws Exception {
        // Given
        when(expertTemplates.create(any())).thenThrow(new IllegalArgumentException("template_name already exists"));

        // When / Then
        mvc.perform(json(post(BASE + "/expert-package-templates"), EXPERT_BODY))
            .andExpect(status().isBadRequest())
            .andExpect(content().json("{\"detail\":\"template_name already exists\"}", true));
    }

    // ------------------------------------------------------------------ mcp templates

    @Test
    void mcpTemplate_crudLifecycle_returnsEnvelope() throws Exception {
        // Given (test_template_crud_lifecycle for /mcp-templates)
        McpTemplateOut created = out(McpTemplateOut.class, "mcp-1");
        McpTemplateOut patched = out(McpTemplateOut.class, "mcp-1");
        when(patched.enabled()).thenReturn(false);
        when(mcpTemplates.create(any())).thenReturn(created);
        when(mcpTemplates.update(eq("mcp-1"), any(McpTemplateUpdateBody.class))).thenReturn(Optional.of(patched));
        when(mcpTemplates.delete("mcp-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/mcp-templates"), MCP_BODY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("mcp-1"));
        mvc.perform(json(patch(BASE + "/mcp-templates/mcp-1"), "{\"enabled\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.enabled").value(false));
        mvc.perform(admin(delete(BASE + "/mcp-templates/mcp-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.deleted").value(true))
            .andExpect(jsonPath("$.data.template_id").value("mcp-1"));
    }

    // ------------------------------------------------------------------ source config templates

    @Test
    void listSourceConfigTemplates_unknownKind_returns422OnKind() throws Exception {
        // Given the kind validator of SourceConfigTemplateListQuery
        // When / Then
        mvc.perform(admin(get(BASE + "/source-config-templates").param("kind", "bogus")))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail[0].loc[0]").value("query"))
            .andExpect(jsonPath("$.detail[0].loc[1]").value("kind"));
        verifyNoInteractions(sourceTemplates);
    }

    // ------------------------------------------------------------------ service config templates

    @Test
    void importServiceConfigTemplates_atomicBatch_mapsRejectionAndKeepsOrder() throws Exception {
        // Given (test_runtime_json_batch_is_atomic_and_shares_containers)
        ServiceConfigTemplateOut first = out(ServiceConfigTemplateOut.class, "s-1");
        when(first.templateName()).thenReturn("First");
        ServiceConfigTemplateOut second = out(ServiceConfigTemplateOut.class, "s-2");
        when(second.templateName()).thenReturn("Second");
        when(serviceTemplates.importTemplates(anyList()))
            .thenThrow(new IllegalArgumentException("main_container_id 'missing' not found"))
            .thenReturn(List.of(first, second))
            .thenThrow(new IllegalArgumentException(
                "container 'batch-shared' conflicts with an existing record"));
        String batch = "{\"templates\":[{\"template_name\":\"First\",\"main_container_id\":\"batch-shared\","
            + "\"data\":{\"config_sync\":{\"containers\":[{\"container_id\":\"batch-shared\","
            + "\"image\":\"test-agent:latest\",\"name\":\"agent\"}]}}},"
            + "{\"template_name\":\"Second\",\"main_container_id\":\"batch-shared\"}]}";

        // When / Then
        mvc.perform(json(post(BASE + "/service-config-templates/import"), batch))
            .andExpect(status().isBadRequest());
        mvc.perform(json(post(BASE + "/service-config-templates/import"), batch))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data[0].template_name").value("First"))
            .andExpect(jsonPath("$.data[1].template_name").value("Second"));
        mvc.perform(json(post(BASE + "/service-config-templates/import"), batch))
            .andExpect(status().isBadRequest())
            .andExpect(content().string(containsString("conflicts with an existing record")));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ServiceConfigTemplateCreateBody>> bodies = ArgumentCaptor.forClass(List.class);
        verify(serviceTemplates, times(3)).importTemplates(bodies.capture());
        assertThat(bodies.getValue()).extracting(ServiceConfigTemplateCreateBody::templateName)
            .containsExactly("First", "Second");
    }

    @Test
    void serviceConfigTemplate_crudLifecycle_returnsEnvelopeAndFinally404() throws Exception {
        // Given (test_template_crud_lifecycle for /service-config-templates)
        ServiceConfigTemplateOut created = out(ServiceConfigTemplateOut.class, "s-1");
        when(created.templateName()).thenReturn("sales-pool");
        ServiceConfigTemplateOut patched = out(ServiceConfigTemplateOut.class, "s-1");
        when(patched.enabled()).thenReturn(false);
        when(serviceTemplates.create(any())).thenReturn(created);
        when(serviceTemplates.get("s-1")).thenReturn(Optional.of(created), Optional.empty());
        when(serviceTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(created), "total", 1));
        when(serviceTemplates.update(eq("s-1"), any(ServiceConfigTemplateUpdateBody.class)))
            .thenReturn(Optional.of(patched));
        when(serviceTemplates.delete("s-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/service-config-templates"), SERVICE_BODY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.message").value("success"))
            .andExpect(jsonPath("$.data.template_id").value("s-1"))
            .andExpect(jsonPath("$.data.template_name").value("sales-pool"));
        mvc.perform(admin(get(BASE + "/service-config-templates/s-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("s-1"));
        mvc.perform(admin(get(BASE + "/service-config-templates").param("page", "1").param("page_size", "50")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.items[0].template_id").value("s-1"));
        mvc.perform(json(patch(BASE + "/service-config-templates/s-1"), "{\"enabled\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.enabled").value(false));
        mvc.perform(admin(delete(BASE + "/service-config-templates/s-1")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\","
                + "\"data\":{\"deleted\":true,\"template_id\":\"s-1\"}}", true));
        mvc.perform(admin(get(BASE + "/service-config-templates/s-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("service config template not found"));
    }

    @Test
    void importServiceConfigTemplates_emptyList_returns422() throws Exception {
        // Given templates: min_length=1
        // When / Then
        mvc.perform(json(post(BASE + "/service-config-templates/import"), "{\"templates\":[]}"))
            .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(serviceTemplates);
    }

    @Test
    void createServiceConfigTemplate_unknownContainerBinding_returns400() throws Exception {
        // Given (test_service_config_template_rejects_unknown_container_binding)
        when(serviceTemplates.create(any())).thenThrow(new IllegalArgumentException(
            "main_container_id 'c-not-exist' is not a known container template"));

        // When / Then
        mvc.perform(json(post(BASE + "/service-config-templates"),
                SERVICE_BODY.replace("\"main_container_id\":\"c-agentserver\"",
                    "\"main_container_id\":\"c-not-exist\"")))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail").value("main_container_id 'c-not-exist' is not a known container template"));
    }

    @Test
    void createServiceConfigTemplate_unmountedVolume_returns400WithClassifiedDetail() throws Exception {
        // Given a Runtime sentence that runtime_validation classifies
        when(serviceTemplates.create(any())).thenThrow(new IllegalArgumentException(
            "volumes not mounted by any container: ['data', 'cache']"));

        // When / Then
        mvc.perform(json(post(BASE + "/service-config-templates"), SERVICE_BODY))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail.code").value("volumes_not_mounted"))
            .andExpect(jsonPath("$.detail.names[0]").value("data"))
            .andExpect(jsonPath("$.detail.names[1]").value("cache"))
            .andExpect(jsonPath("$.detail.name").value("data, cache"));
    }

    @Test
    void updateServiceConfigTemplate_inUse_returns400WithCount() throws Exception {
        // Given
        when(serviceTemplates.update(eq("s-1"), any(ServiceConfigTemplateUpdateBody.class)))
            .thenThrow(new TemplateInUseError("service_config_template_in_use", 3));

        // When / Then
        mvc.perform(json(patch(BASE + "/service-config-templates/s-1"), "{\"enabled\":false}"))
            .andExpect(status().isBadRequest())
            .andExpect(content().json("{\"detail\":{\"code\":\"service_config_template_in_use\","
                + "\"message\":\"service_config_template_in_use: 3\",\"count\":3}}", true));
    }

    @Test
    void deleteServiceConfigTemplate_inUseOrOk_map400And200() throws Exception {
        // Given
        when(serviceTemplates.delete("s-1")).thenThrow(new TemplateInUseError("service_config_template_in_use", 1));
        when(serviceTemplates.delete("s-2")).thenReturn(true);

        // When / Then
        mvc.perform(admin(delete(BASE + "/service-config-templates/s-1")))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail.count").value(1));
        mvc.perform(admin(delete(BASE + "/service-config-templates/s-2")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\","
                + "\"data\":{\"deleted\":true,\"template_id\":\"s-2\"}}", true));
    }

    // ------------------------------------------------------------------ container templates

    @Test
    void containerTemplate_crudLifecycle_returnsEnvelopeAndFinally404() throws Exception {
        // Given (test_container_template_crud_lifecycle)
        ServiceConfigContainerOut created = out(ServiceConfigContainerOut.class, "ct-1");
        when(created.containerId()).thenReturn("c-agentserver");
        when(created.referenceCount()).thenReturn(0);
        ServiceConfigContainerOut renamed = out(ServiceConfigContainerOut.class, "ct-1");
        when(renamed.templateName()).thenReturn("renamed container template");
        when(containerTemplates.create(any())).thenReturn(created);
        when(containerTemplates.get("ct-1")).thenReturn(Optional.of(created), Optional.empty());
        when(containerTemplates.listContainers(any())).thenReturn(Map.of("items", List.of(created), "total", 1));
        when(containerTemplates.update(eq("ct-1"), any(ServiceConfigContainerUpdateBody.class)))
            .thenReturn(Optional.of(renamed));
        when(containerTemplates.delete("ct-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/container-templates"), CONTAINER_BODY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("ct-1"))
            .andExpect(jsonPath("$.data.container_id").value("c-agentserver"))
            .andExpect(jsonPath("$.data.reference_count").value(0));
        mvc.perform(admin(get(BASE + "/container-templates/ct-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("ct-1"));
        mvc.perform(admin(get(BASE + "/container-templates").param("page", "1").param("page_size", "50")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(1));
        mvc.perform(json(patch(BASE + "/container-templates/ct-1"),
                "{\"template_name\":\"renamed container template\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_name").value("renamed container template"));
        mvc.perform(admin(delete(BASE + "/container-templates/ct-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("ct-1"));
        mvc.perform(admin(get(BASE + "/container-templates/ct-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("container template not found"));

        ArgumentCaptor<ServiceConfigContainerListQuery> query =
            ArgumentCaptor.forClass(ServiceConfigContainerListQuery.class);
        verify(containerTemplates).listContainers(query.capture());
        assertThat(query.getValue().pageSize()).isEqualTo(50);
    }

    @Test
    void deleteContainerTemplate_boundByRuntimeTemplate_returns400() throws Exception {
        // Given (test_container_template_delete_blocked_when_bound)
        when(containerTemplates.delete("ct-1")).thenThrow(new TemplateInUseError("container_template_in_use", 1));

        // When / Then
        mvc.perform(admin(delete(BASE + "/container-templates/ct-1")))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail.code").value("container_template_in_use"))
            .andExpect(jsonPath("$.detail.count").value(1));
    }
}
