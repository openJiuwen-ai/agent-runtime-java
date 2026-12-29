/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static com.openjiuwen.manager.server.routers.TemplateRouterTestHarness.ADMIN_TOKEN;
import static com.openjiuwen.manager.server.routers.TemplateRouterTestHarness.USER_TOKEN;
import static com.openjiuwen.manager.server.routers.TemplateRouterTestHarness.out;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.core.template.A2ADiscoveryError;
import com.openjiuwen.manager.server.core.template.A2ADiscoverySettingsService;
import com.openjiuwen.manager.server.core.template.A2AAccessPolicyTemplateService;
import com.openjiuwen.manager.server.core.template.A2AOutboundTemplateService;
import com.openjiuwen.manager.server.core.template.A2aDiscovery;
import com.openjiuwen.manager.server.core.template.AgentTemplateService;
import com.openjiuwen.manager.server.core.template.EmbeddingTemplateService;
import com.openjiuwen.manager.server.core.template.ExtensionConfigTemplateService;
import com.openjiuwen.manager.server.core.template.ModelTemplateNameDuplicated;
import com.openjiuwen.manager.server.core.template.ModelTemplateService;
import com.openjiuwen.manager.server.core.template.SkillPrebuiltTemplateService;
import com.openjiuwen.manager.server.core.template.TemplateInUseError;
import com.openjiuwen.manager.server.core.template.TemplateMutationBusy;
import com.openjiuwen.manager.server.core.template.TemplateMutationTimeout;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateOut;
import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateEditOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ModelTemplateOut;
import com.openjiuwen.manager.server.schemas.ModelTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateOut;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tests of {@link TemplateRouters} (first half of manager_server/routers/template_routers.py).
 *
 * <p>Ports the HTTP-level checks of tests/unit_tests/manager/test_template_routers.py and
 * test_a2a_template_routers.py: paths, methods, status codes, {@code detail} bodies of every error branch, the
 * admin guard and the query/path validation. The services are mocks; their own behaviour is covered by the
 * core/template tests.
 *
 * @since 2026-12-18
 */
class TemplateRoutersTest {
    private static final String BASE = "/api/v1";

    private AuthGuards guards;

    private DbHandler handler;

    private A2aDiscovery discovery;

    private A2ADiscoverySettingsService settings;

    private A2AOutboundTemplateService outbound;

    private A2AAccessPolicyTemplateService policies;

    private AgentTemplateService agentTemplates;

    private ModelTemplateService modelTemplates;

    private EmbeddingTemplateService embeddingTemplates;

    private ExtensionConfigTemplateService extensionTemplates;

    private SkillPrebuiltTemplateService skillTemplates;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        guards = TemplateRouterTestHarness.adminGuards();
        handler = mock(DbHandler.class);
        discovery = mock(A2aDiscovery.class);
        settings = mock(A2ADiscoverySettingsService.class);
        outbound = mock(A2AOutboundTemplateService.class);
        policies = mock(A2AAccessPolicyTemplateService.class);
        agentTemplates = mock(AgentTemplateService.class);
        modelTemplates = mock(ModelTemplateService.class);
        embeddingTemplates = mock(EmbeddingTemplateService.class);
        extensionTemplates = mock(ExtensionConfigTemplateService.class);
        skillTemplates = mock(SkillPrebuiltTemplateService.class);
        TemplateRouterSupport support = new TemplateRouterSupport(TemplateRouterTestHarness.objectMapper());
        TemplateRouters controller = new TemplateRouters(guards, support, handler, discovery, settings, outbound,
            policies, agentTemplates, modelTemplates, embeddingTemplates, extensionTemplates, skillTemplates);
        mvc = TemplateRouterTestHarness.mockMvc(controller);
    }

    private static MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
        return request.header("Authorization", ADMIN_TOKEN);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return admin(request).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    // ------------------------------------------------------------------ guards

    @Test
    void requireAdmin_missingToken_returns401BeforeBodyValidation() throws Exception {
        // Given no Authorization header and an invalid body
        // When
        mvc.perform(post(BASE + "/model-templates").contentType(MediaType.APPLICATION_JSON).content("{}"))
            // Then the dependency error wins over the 422 body error, as in FastAPI
            .andExpect(status().isUnauthorized())
            .andExpect(header().string("WWW-Authenticate", "Bearer"))
            .andExpect(jsonPath("$.detail").value("unauthorized"));
        verifyNoInteractions(modelTemplates);
    }

    @Test
    void requireAdmin_nonAdminUser_returns403() throws Exception {
        // Given a logged-in user without the platform admin role
        // When
        mvc.perform(get(BASE + "/a2a-discovery-settings").header("Authorization", USER_TOKEN))
            // Then
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.detail").value("admin required"));
        verifyNoInteractions(settings);
    }

    // ------------------------------------------------------------------ a2a discovery settings

    @Test
    void getA2aDiscoverySettings_defaults_returnsAllSwitchesOff() throws Exception {
        // Given
        when(settings.get()).thenReturn(new A2ADiscoverySettingsBody(false, false, false));

        // When / Then (test_a2a_discovery_settings_are_persisted, initial read)
        mvc.perform(admin(get(BASE + "/a2a-discovery-settings")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\","
                + "\"data\":{\"allow_http\":false,\"allow_private_network\":false,\"allow_public_http\":false}}",
                true));
    }

    @Test
    void updateA2aDiscoverySettings_success_disablesAndSyncsThenReturnsSaved() throws Exception {
        // Given
        A2ADiscoverySettingsBody saved = new A2ADiscoverySettingsBody(true, true, true);
        when(settings.update(any())).thenReturn(saved);

        // When
        mvc.perform(json(put(BASE + "/a2a-discovery-settings"),
                "{\"allow_http\":true,\"allow_private_network\":true,\"allow_public_http\":true}"))
            // Then
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.allow_http").value(true))
            .andExpect(jsonPath("$.data.allow_private_network").value(true))
            .andExpect(jsonPath("$.data.allow_public_http").value(true));
        verify(outbound).disableDisallowed(saved);
        verify(settings).sync(saved);
    }

    @Test
    void updateA2aDiscoverySettings_disableFails_stillSyncsAndReturns502() throws Exception {
        // Given the disable step fails
        A2ADiscoverySettingsBody saved = new A2ADiscoverySettingsBody(false, false, false);
        when(settings.update(any())).thenReturn(saved);
        when(outbound.disableDisallowed(saved)).thenThrow(new IllegalStateException("gateway-1 timeout"));

        // When
        mvc.perform(json(put(BASE + "/a2a-discovery-settings"),
                "{\"allow_http\":false,\"allow_private_network\":false,\"allow_public_http\":false}"))
            // Then the sync still ran and the answer is 502 "saved, sync incomplete"
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.detail").value(
                "Network settings saved, but Gateway synchronization is incomplete. Save again to retry."));
        verify(settings).sync(saved);
    }

    @Test
    void updateA2aDiscoverySettings_syncFails_returns502() throws Exception {
        // Given
        A2ADiscoverySettingsBody saved = new A2ADiscoverySettingsBody(false, false, false);
        when(settings.update(any())).thenReturn(saved);
        doThrow(new IllegalStateException("test gateway timeout")).when(settings).sync(saved);

        // When / Then
        mvc.perform(json(put(BASE + "/a2a-discovery-settings"),
                "{\"allow_http\":false,\"allow_private_network\":false,\"allow_public_http\":false}"))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.detail", containsString("saved")));
    }

    @Test
    void updateA2aDiscoverySettings_unknownField_returns422() throws Exception {
        // Given extra="forbid" on A2ADiscoverySettingsBody
        // When / Then
        mvc.perform(json(put(BASE + "/a2a-discovery-settings"),
                "{\"allow_http\":false,\"allow_private_network\":false,\"allow_public_http\":false,\"x\":1}"))
            .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(settings);
    }

    // ------------------------------------------------------------------ a2a outbound templates

    @Test
    void discoverA2aOutboundTemplate_discoveryError_returns400WithCodeAndSummary() throws Exception {
        // Given
        when(discovery.createCandidate(any(), anyString(), isNull()))
            .thenThrow(new A2ADiscoveryError("TARGET_BLOCKED", "Loopback targets are not allowed"));

        // When / Then
        mvc.perform(json(post(BASE + "/a2a-outbound-discoveries"), "{\"url\":\"https://agents.example.com\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(content().json(
                "{\"detail\":{\"code\":\"TARGET_BLOCKED\",\"message\":\"Loopback targets are not allowed\"}}",
                true));
    }

    @Test
    void discoverA2aOutboundTemplate_success_returnsCandidate() throws Exception {
        // Given
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("discovery_id", "d-1");
        when(discovery.createCandidate(eq(handler), eq("https://agents.example.com"), isNull()))
            .thenReturn(candidate);

        // When / Then
        mvc.perform(json(post(BASE + "/a2a-outbound-discoveries"), "{\"url\":\"https://agents.example.com\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.discovery_id").value("d-1"));
    }

    @Test
    void createA2aOutboundTemplate_discoveryError_returns400WithPlainSummary() throws Exception {
        // Given a used or expired candidate (test_discovery_candidate_is_single_use_and_expires)
        when(outbound.create(any())).thenThrow(new A2ADiscoveryError("DISCOVERY_EXPIRED", "candidate expired"));

        // When / Then: this route renders str(exc), not the {code, message} object
        mvc.perform(json(post(BASE + "/a2a-outbound-templates"),
                "{\"discovery_id\":\"d-1\",\"template_name\":\"Weather Agent\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(content().json("{\"detail\":\"candidate expired\"}", true));
    }

    @Test
    void createA2aOutboundTemplate_duplicateRegistration_returns400() throws Exception {
        // Given (test_duplicate_registration_does_not_consume_candidate)
        when(outbound.create(any())).thenThrow(new IllegalArgumentException("agent already registered"));

        // When / Then
        mvc.perform(json(post(BASE + "/a2a-outbound-templates"),
                "{\"discovery_id\":\"d-1\",\"template_name\":\"Weather Agent\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail").value("agent already registered"));
    }

    @Test
    void getA2aOutboundTemplate_missing_returns404() throws Exception {
        // Given
        when(outbound.get("t-1")).thenReturn(Optional.empty());
        when(outbound.getForEdit("t-1")).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(admin(get(BASE + "/a2a-outbound-templates/t-1")))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\":\"a2a outbound template not found\"}", true));
        mvc.perform(admin(get(BASE + "/a2a-outbound-templates/t-1/edit")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a outbound template not found"));
    }

    @Test
    void getA2aOutboundTemplate_present_returnsDetailAndEditView() throws Exception {
        // Given
        A2AOutboundTemplateOut detail = out(A2AOutboundTemplateOut.class, "t-1");
        A2AOutboundTemplateEditOut edit = out(A2AOutboundTemplateEditOut.class, "t-1");
        when(outbound.get("t-1")).thenReturn(Optional.of(detail));
        when(outbound.getForEdit("t-1")).thenReturn(Optional.of(edit));

        // When / Then
        mvc.perform(admin(get(BASE + "/a2a-outbound-templates/t-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("t-1"));
        mvc.perform(admin(get(BASE + "/a2a-outbound-templates/t-1/edit")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("t-1"));
    }

    @Test
    void deleteA2aOutboundTemplate_referencedByPolicy_returns400() throws Exception {
        // Given (test_a2a_policy_validates_members_revisions_and_blocks_agent_delete)
        when(outbound.delete("t-1")).thenThrow(new TemplateInUseError("a2a_outbound_in_use", 1));

        // When / Then
        mvc.perform(admin(delete(BASE + "/a2a-outbound-templates/t-1")))
            .andExpect(status().isBadRequest())
            .andExpect(content().json(
                "{\"detail\":{\"code\":\"a2a_outbound_in_use\",\"message\":\"a2a_outbound_in_use: 1\",\"count\":1}}",
                true));
    }

    @Test
    void deleteA2aOutboundTemplate_existing_returnsDeletedWithoutTemplateId() throws Exception {
        // Given
        when(outbound.delete("t-1")).thenReturn(true);
        when(outbound.delete("t-2")).thenReturn(false);

        // When / Then
        mvc.perform(admin(delete(BASE + "/a2a-outbound-templates/t-1")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true}}", true));
        mvc.perform(admin(delete(BASE + "/a2a-outbound-templates/t-2")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a outbound template not found"));
    }

    @Test
    void refreshA2aOutboundTemplate_fetchFails_returns400WithCodeAndSummary() throws Exception {
        // Given (test_refresh_failure_is_non_2xx_and_persists_error)
        when(outbound.refresh("t-1")).thenThrow(new A2ADiscoveryError("CARD_FETCH_FAILED", "card fetch failed"));

        // When / Then
        mvc.perform(admin(post(BASE + "/a2a-outbound-templates/t-1:refresh")))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail.code").value("CARD_FETCH_FAILED"))
            .andExpect(jsonPath("$.detail.message").value("card fetch failed"));
    }

    @Test
    void refreshA2aOutboundTemplate_missingAndPresent_map404And200() throws Exception {
        // Given
        when(outbound.refresh("gone")).thenReturn(Optional.empty());
        A2AOutboundTemplateOut refreshed = out(A2AOutboundTemplateOut.class, "t-1");
        when(outbound.refresh("t-1")).thenReturn(Optional.of(refreshed));

        // When / Then
        mvc.perform(admin(post(BASE + "/a2a-outbound-templates/gone:refresh")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a outbound template not found"));
        mvc.perform(admin(post(BASE + "/a2a-outbound-templates/t-1:refresh")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("t-1"));
    }

    @Test
    void confirmA2aOutboundTemplateRevision_reject_passesDecisionAndMapsValueError() throws Exception {
        // Given
        A2AOutboundTemplateOut confirmed = out(A2AOutboundTemplateOut.class, "t-1");
        when(outbound.confirmRevision("t-1", false)).thenReturn(Optional.of(confirmed));
        when(outbound.confirmRevision("t-2", true)).thenThrow(new IllegalArgumentException("no pending revision"));

        // When / Then (test_reject_pending_revision_keeps_confirmed_card)
        mvc.perform(json(post(BASE + "/a2a-outbound-templates/t-1:confirm-revision"), "{\"accept\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("t-1"));
        mvc.perform(json(post(BASE + "/a2a-outbound-templates/t-2:confirm-revision"), "{\"accept\":true}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail").value("no pending revision"));
    }

    @Test
    void updateA2aOutboundTemplate_missing_returns404() throws Exception {
        // Given
        when(outbound.update(eq("t-1"), any(A2AOutboundTemplateUpdateBody.class)))
            .thenReturn(Optional.empty());

        // When / Then
        mvc.perform(json(patch(BASE + "/a2a-outbound-templates/t-1"), "{\"credential\":\"\"}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a outbound template not found"));
    }

    @Test
    void updateA2aOutboundTemplate_forgedAgentCard_returns422() throws Exception {
        // Given extra="forbid" (test_a2a_agent_rejects_card_mutation_and_unsafe_card_path)
        // When / Then
        mvc.perform(json(patch(BASE + "/a2a-outbound-templates/t-1"), "{\"agent_card\":{\"name\":\"forged\"}}"))
            .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(outbound);
    }

    @Test
    void listA2aOutboundTemplates_defaults_bindsPageOneSizeTwenty() throws Exception {
        // Given
        when(outbound.listTemplates(any())).thenReturn(Map.of("items", List.of(), "total", 0));

        // When / Then
        mvc.perform(admin(get(BASE + "/a2a-outbound-templates")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(0));
        ArgumentCaptor<A2AOutboundTemplateListQuery> query =
            ArgumentCaptor.forClass(A2AOutboundTemplateListQuery.class);
        verify(outbound).listTemplates(query.capture());
        assertThat(query.getValue().page()).isEqualTo(1);
        assertThat(query.getValue().pageSize()).isEqualTo(20);
    }

    // ------------------------------------------------------------------ a2a access policies

    @Test
    void createA2aAccessPolicy_unknownMember_returns400NamingIt() throws Exception {
        // Given (test_a2a_policy_rejects_unknown_member)
        when(policies.create(any())).thenThrow(new IllegalArgumentException(
            "unknown a2a outbound template: missing-template"));

        // When / Then
        mvc.perform(json(post(BASE + "/a2a-access-policies"),
                "{\"policy_name\":\"Broken policy\",\"mode\":\"allowlist\","
                    + "\"member_template_ids\":[\"missing-template\"]}"))
            .andExpect(status().isBadRequest())
            .andExpect(content().string(containsString("missing-template")));
    }

    @Test
    void deleteA2aAccessPolicy_referencedByAgentTemplate_returns400() throws Exception {
        // Given (test_a2a_policy_update_rejects_unknown_member_and_delete_blocks_agent_ref)
        when(policies.delete("p-1")).thenThrow(new IllegalArgumentException(
            "a2a access policy is referenced by an agent template"));
        when(policies.delete("p-2")).thenReturn(true);
        when(policies.delete("p-3")).thenReturn(false);

        // When / Then
        mvc.perform(admin(delete(BASE + "/a2a-access-policies/p-1")))
            .andExpect(status().isBadRequest())
            .andExpect(content().string(containsString("referenced by an agent template")));
        mvc.perform(admin(delete(BASE + "/a2a-access-policies/p-2")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true}}", true));
        mvc.perform(admin(delete(BASE + "/a2a-access-policies/p-3")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a access policy not found"));
    }

    @Test
    void updateA2aAccessPolicy_unknownMemberOrMissing_map400And404() throws Exception {
        // Given
        when(policies.update(eq("p-1"), any())).thenThrow(new IllegalArgumentException("missing-template"));
        when(policies.update(eq("p-2"), any())).thenReturn(Optional.empty());
        when(policies.get("p-2")).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(json(patch(BASE + "/a2a-access-policies/p-1"),
                "{\"member_template_ids\":[\"missing-template\"]}"))
            .andExpect(status().isBadRequest());
        mvc.perform(json(patch(BASE + "/a2a-access-policies/p-2"), "{\"mode\":\"denylist\"}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a access policy not found"));
        mvc.perform(admin(get(BASE + "/a2a-access-policies/p-2")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("a2a access policy not found"));
    }

    @Test
    void getA2aAccessPolicy_present_returnsPolicy() throws Exception {
        // Given
        A2AAccessPolicyTemplateOut policy = mock(A2AAccessPolicyTemplateOut.class);
        when(policy.policyId()).thenReturn("p-1");
        when(policy.referenceCount()).thenReturn(1);
        when(policies.get("p-1")).thenReturn(Optional.of(policy));

        // When / Then
        mvc.perform(admin(get(BASE + "/a2a-access-policies/p-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.policy_id").value("p-1"))
            .andExpect(jsonPath("$.data.reference_count").value(1));
    }

    @Test
    void getA2aAccessPolicy_idLongerThan100_returns422OnPolicyIdPath() throws Exception {
        // Given TemplateIdPath max_length=100
        String longId = "p".repeat(101);

        // When / Then
        mvc.perform(admin(get(BASE + "/a2a-access-policies/" + longId)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail[0].type").value("string_too_long"))
            .andExpect(jsonPath("$.detail[0].loc[0]").value("path"))
            .andExpect(jsonPath("$.detail[0].loc[1]").value("policy_id"))
            .andExpect(jsonPath("$.detail[0].ctx.max_length").value(100));
        verifyNoInteractions(policies);
    }

    // ------------------------------------------------------------------ agent templates

    @Test
    void listAgentTemplates_trailingSlash_served() throws Exception {
        // Given
        when(agentTemplates.list(any())).thenReturn(Map.of("items", List.of(), "total", 0));

        // When / Then
        mvc.perform(admin(get(BASE + "/agent-templates/")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    void agentTemplates_withoutTrailingSlash_returns404WithoutRedirect() throws Exception {
        // Given the collection route is declared only as "/agent-templates/" and the Python app is built with
        // redirect_slashes=False (manager_server/app.py)
        // When / Then: no route matches, so the plain 404 wins even without a token
        mvc.perform(admin(get(BASE + "/agent-templates").queryParam("page", "2")))
            .andExpect(status().isNotFound())
            .andExpect(header().doesNotExist("Location"))
            .andExpect(jsonPath("$.detail").value("Not Found"));
        mvc.perform(json(post(BASE + "/agent-templates"), "{\"template_name\":\"x\"}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("Not Found"));
        verifyNoInteractions(agentTemplates);
    }

    @Test
    void createAgentTemplate_unknownPolicy_returns400() throws Exception {
        // Given (test_agent_template_rejects_invalid_a2a_policy_references)
        when(agentTemplates.create(any())).thenThrow(new IllegalArgumentException(
            "a2a_access_policy not found: missing-policy"));

        // When / Then
        mvc.perform(json(post(BASE + "/agent-templates/"),
                "{\"template_name\":\"Unknown policy\",\"template_ref\":{\"a2a_access_policy\":[\"missing-policy\"]}}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail").value("a2a_access_policy not found: missing-policy"));
    }

    @Test
    void createAgentTemplate_success_returnsRow() throws Exception {
        // Given
        Map<String, Object> created = new LinkedHashMap<>();
        created.put("template_id", "a-1");
        created.put("template_name", "Update target");
        when(agentTemplates.create(any())).thenReturn(created);

        // When / Then
        mvc.perform(json(post(BASE + "/agent-templates/"), "{\"template_name\":\"Update target\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("a-1"));
    }

    @Test
    void updateAgentTemplate_busy_returns409WithCode() throws Exception {
        // Given
        when(agentTemplates.update(eq("a-1"), any())).thenThrow(new TemplateMutationBusy());

        // When / Then
        mvc.perform(json(patch(BASE + "/agent-templates/a-1"), "{\"description\":\"x\"}"))
            .andExpect(status().isConflict())
            .andExpect(content().json("{\"detail\":{\"code\":\"template_busy\","
                + "\"message\":\"This template is being changed. Retry shortly.\"}}", true));
    }

    @Test
    void updateAgentTemplate_timeout_returns502WithMessage() throws Exception {
        // Given
        when(agentTemplates.update(eq("a-1"), any())).thenThrow(new TemplateMutationTimeout("mutation timed out"));

        // When / Then
        mvc.perform(json(patch(BASE + "/agent-templates/a-1"), "{\"description\":\"x\"}"))
            .andExpect(status().isBadGateway())
            .andExpect(content().json("{\"detail\":\"mutation timed out\"}", true));
    }

    @Test
    void updateAgentTemplate_inUseAndMissing_map400And404() throws Exception {
        // Given
        when(agentTemplates.update(eq("a-1"), any())).thenThrow(new TemplateInUseError("agent_template_in_use", 2));
        when(agentTemplates.update(eq("a-2"), any())).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(json(patch(BASE + "/agent-templates/a-1"), "{\"enabled\":false}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail.code").value("agent_template_in_use"))
            .andExpect(jsonPath("$.detail.count").value(2));
        mvc.perform(json(patch(BASE + "/agent-templates/a-2"), "{\"enabled\":false}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("agent_template not found"));
    }

    @Test
    void deleteAgentTemplate_outcomes_mapBusyOkAndMissing() throws Exception {
        // Given
        when(agentTemplates.delete("a-1")).thenThrow(new TemplateMutationBusy());
        when(agentTemplates.delete("a-2")).thenReturn(true);
        when(agentTemplates.delete("a-3")).thenReturn(false);

        // When / Then
        mvc.perform(admin(delete(BASE + "/agent-templates/a-1")))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.detail.code").value("template_busy"));
        mvc.perform(admin(delete(BASE + "/agent-templates/a-2")))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true}}", true));
        mvc.perform(admin(delete(BASE + "/agent-templates/a-3")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("agent_template not found"));
    }

    @Test
    void getAgentTemplate_missing_returns404() throws Exception {
        // Given
        when(agentTemplates.get("a-1")).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(admin(get(BASE + "/agent-templates/a-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("agent_template not found"));
    }

    // ------------------------------------------------------------------ model templates

    private static final String MODEL_BODY = "{\"template_name\":\"global-economy\",\"description\":\"fallback\","
        + "\"model_type\":[\"default\"],\"api_base\":\"https://api.openai.com/v1\",\"api_key\":\"sk-demo-global\","
        + "\"model_id\":\"gpt-4o-mini\",\"model_provider\":\"openai\","
        + "\"parameters\":{\"temperature\":0.7,\"max_tokens\":4096},\"enabled\":true,\"data\":{}}";

    @Test
    void modelTemplateCrud_lifecycle_returnsEnvelopeAndFinally404() throws Exception {
        // Given (test_template_crud_lifecycle for /model-templates)
        ModelTemplateOut created = out(ModelTemplateOut.class, "m-1");
        when(created.templateName()).thenReturn("global-economy");
        ModelTemplateOut patched = out(ModelTemplateOut.class, "m-1");
        when(patched.enabled()).thenReturn(false);
        when(modelTemplates.create(any())).thenReturn(created);
        when(modelTemplates.get("m-1")).thenReturn(Optional.of(created), Optional.empty());
        when(modelTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(created), "total", 1));
        when(modelTemplates.update(eq("m-1"), any(ModelTemplateUpdateBody.class)))
            .thenReturn(Optional.of(patched));
        when(modelTemplates.delete("m-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/model-templates"), MODEL_BODY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("m-1"))
            .andExpect(jsonPath("$.data.template_name").value("global-economy"));
        mvc.perform(admin(get(BASE + "/model-templates/m-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("m-1"));
        mvc.perform(admin(get(BASE + "/model-templates").param("page", "1").param("page_size", "50")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.items[0].template_id").value("m-1"));
        mvc.perform(json(patch(BASE + "/model-templates/m-1"), "{\"enabled\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.enabled").value(false));
        mvc.perform(admin(delete(BASE + "/model-templates/m-1")))
            .andExpect(status().isOk())
            .andExpect(content().json(
                "{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true,\"template_id\":\"m-1\"}}", true));
        mvc.perform(admin(get(BASE + "/model-templates/m-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("model template not found"));
    }

    @Test
    void createModelTemplate_duplicatedName_returns409WithCode() throws Exception {
        // Given
        when(modelTemplates.create(any())).thenThrow(new ModelTemplateNameDuplicated("global-economy"));

        // When / Then
        mvc.perform(json(post(BASE + "/model-templates"), MODEL_BODY))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.detail.code").value("model_template_name_duplicated"))
            .andExpect(jsonPath("$.detail.message").isString());
    }

    @Test
    void createModelTemplate_classifiedRuntimeError_returns400WithLocalizableCode() throws Exception {
        // Given a foundation sentence that runtime_validation classifies
        when(modelTemplates.create(any())).thenThrow(new IllegalArgumentException(
            "containers[0].env[1].name 'FOO' duplicates an earlier env entry"));

        // When / Then
        mvc.perform(json(post(BASE + "/model-templates"), MODEL_BODY))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail.code").value("duplicate_env_name"))
            .andExpect(jsonPath("$.detail.name").value("FOO"));
    }

    @Test
    void listModelTemplates_filterByModelType_bindsQueryWithDefaults() throws Exception {
        // Given (test_model_template_list_filter_by_model_type)
        when(modelTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(), "total", 0));

        // When
        mvc.perform(admin(get(BASE + "/model-templates").param("model_type", "vision").param("enabled", "yes")))
            .andExpect(status().isOk());

        // Then: pydantic lax parsing ("yes" is true) and the declared defaults
        ArgumentCaptor<ModelTemplateListQuery> query = ArgumentCaptor.forClass(ModelTemplateListQuery.class);
        verify(modelTemplates).listTemplates(query.capture());
        assertThat(query.getValue().modelType()).isEqualTo("vision");
        assertThat(query.getValue().enabled()).isTrue();
        assertThat(query.getValue().page()).isEqualTo(1);
        assertThat(query.getValue().pageSize()).isEqualTo(20);
    }

    @Test
    void listModelTemplates_repeatedParameter_lastValueWins() throws Exception {
        // Given
        when(modelTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(), "total", 0));

        // When
        mvc.perform(admin(get(BASE + "/model-templates").param("page", "2", "3")))
            .andExpect(status().isOk());

        // Then
        ArgumentCaptor<ModelTemplateListQuery> query = ArgumentCaptor.forClass(ModelTemplateListQuery.class);
        verify(modelTemplates).listTemplates(query.capture());
        assertThat(query.getValue().page()).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({
        "page_size, 500, less_than_equal",
        "page, 0, greater_than_equal",
        "page, abc, int_parsing",
        "enabled, maybe, bool_parsing",
    })
    void listModelTemplates_invalidQuery_returns422WithPydanticItem(String name, String value, String type)
        throws Exception {
        // Given an invalid query parameter
        // When / Then
        mvc.perform(admin(get(BASE + "/model-templates").param(name, value)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail[0].type").value(type))
            .andExpect(jsonPath("$.detail[0].loc[0]").value("query"))
            .andExpect(jsonPath("$.detail[0].loc[1]").value(name))
            .andExpect(jsonPath("$.detail[0].input").value(value));
        verify(modelTemplates, never()).listTemplates(any());
    }

    @Test
    void testModelTemplateConnection_missing_returns404() throws Exception {
        // Given
        when(modelTemplates.testConnection("m-1")).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(admin(post(BASE + "/model-templates/m-1/test-connection")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("model template not found"));
    }

    // ------------------------------------------------------------------ embedding / extension config

    @Test
    void deleteEmbeddingTemplate_outcomes_returnTemplateIdOr404() throws Exception {
        // Given
        when(embeddingTemplates.delete("e-1")).thenReturn(true);
        when(embeddingTemplates.delete("e-2")).thenReturn(false);

        // When / Then
        mvc.perform(admin(delete(BASE + "/embedding-templates/e-1")))
            .andExpect(status().isOk())
            .andExpect(content().json(
                "{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true,\"template_id\":\"e-1\"}}", true));
        mvc.perform(admin(delete(BASE + "/embedding-templates/e-2")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("embedding template not found"));
    }

    @Test
    void listExtensionConfigTemplates_componentAndHookType_bindsFilters() throws Exception {
        // Given (test_extension_config_template_list_filter)
        when(extensionTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(), "total", 0));

        // When
        mvc.perform(admin(get(BASE + "/extension-config-templates")
                .param("component", "gateway").param("hook_type", "pre_request")))
            .andExpect(status().isOk());

        // Then
        ArgumentCaptor<ExtensionConfigTemplateListQuery> query =
            ArgumentCaptor.forClass(ExtensionConfigTemplateListQuery.class);
        verify(extensionTemplates).listTemplates(query.capture());
        assertThat(query.getValue().component()).isEqualTo("gateway");
        assertThat(query.getValue().hookType()).isEqualTo("pre_request");
    }

    @Test
    void extensionConfigTemplateCrud_lifecycle_returnsEnvelopeAndFinally404() throws Exception {
        // Given (test_template_crud_lifecycle for /extension-config-templates, payload E1 of demo_payloads)
        String body = "{\"template_name\":\"Gateway pre-request auth\",\"description\":\"pre-request check\","
            + "\"component\":\"gateway\",\"hook_type\":\"pre_request\",\"hook_config\":{\"handler\":"
            + "\"hooks.auth.pre_request\",\"params\":{\"require_token\":true,\"allowed_roles\":[\"user\",\"admin\"]}},"
            + "\"custom_config\":{\"auth_header\":\"Authorization\"},\"enabled\":true,\"data\":{\"demo\":\"e1\"}}";
        ExtensionConfigTemplateOut created = out(ExtensionConfigTemplateOut.class, "x-1");
        when(created.templateName()).thenReturn("Gateway pre-request auth");
        ExtensionConfigTemplateOut patched = out(ExtensionConfigTemplateOut.class, "x-1");
        when(patched.enabled()).thenReturn(false);
        when(extensionTemplates.create(any())).thenReturn(created);
        when(extensionTemplates.get("x-1")).thenReturn(Optional.of(created), Optional.empty());
        when(extensionTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(created), "total", 1));
        when(extensionTemplates.update(eq("x-1"), any(ExtensionConfigTemplateUpdateBody.class)))
            .thenReturn(Optional.of(patched));
        when(extensionTemplates.delete("x-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/extension-config-templates"), body))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.message").value("success"))
            .andExpect(jsonPath("$.data.template_id").value("x-1"))
            .andExpect(jsonPath("$.data.template_name").value("Gateway pre-request auth"));
        mvc.perform(admin(get(BASE + "/extension-config-templates/x-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("x-1"));
        mvc.perform(admin(get(BASE + "/extension-config-templates").param("page", "1").param("page_size", "50")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.items[0].template_id").value("x-1"));
        mvc.perform(json(patch(BASE + "/extension-config-templates/x-1"), "{\"enabled\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.enabled").value(false));
        mvc.perform(admin(delete(BASE + "/extension-config-templates/x-1")))
            .andExpect(status().isOk())
            .andExpect(content().json(
                "{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true,\"template_id\":\"x-1\"}}", true));
        mvc.perform(admin(get(BASE + "/extension-config-templates/x-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("extension config template not found"));
    }

    @Test
    void getExtensionConfigTemplate_missing_returns404() throws Exception {
        // Given
        when(extensionTemplates.get("x-1")).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(admin(get(BASE + "/extension-config-templates/x-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail").value("extension config template not found"));
    }

    // ------------------------------------------------------------------ skill prebuilt templates

    @ParameterizedTest
    @CsvSource({
        "zh, 预置技能模板不存在或已被删除，请刷新列表后重试",
        "en, Preset skill template not found or deleted. Refresh the list and try again.",
    })
    void updateSkillPrebuiltTemplate_deletedConcurrently_returnsLocalized404(String language, String expected)
        throws Exception {
        // Given (test_skill_prebuilt_not_found_detail_localized)
        when(skillTemplates.update(eq("w-1"),
                any(SkillPrebuiltTemplateUpdateBody.class)))
            .thenReturn(Optional.empty());

        // When / Then
        mvc.perform(json(patch(BASE + "/skill-prebuilt-templates/w-1"), "{\"description\":\"saved after delete\"}")
                .header("X-Language", language))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail.code").value("skill_prebuilt_template_not_found"))
            .andExpect(jsonPath("$.detail.message").value(expected));
    }

    @Test
    void skillPrebuiltTemplateCrud_lifecycle_returnsEnvelopeAndFinally404() throws Exception {
        // Given (test_template_crud_lifecycle for /skill-prebuilt-templates, payload W1 of demo_payloads)
        String body = "{\"template_name\":\"Sales weather skill\",\"description\":\"sales may use search/weather\","
            + "\"skill_id\":\"search/weather\","
            + "\"package_url\":\"https://artifacts.example.com/skills/weather-1.2.0.zip\","
            + "\"enabled\":true,\"data\":{\"demo\":\"w1\"}}";
        SkillPrebuiltTemplateOut created = out(SkillPrebuiltTemplateOut.class, "w-1");
        when(created.templateName()).thenReturn("Sales weather skill");
        SkillPrebuiltTemplateOut patched = out(SkillPrebuiltTemplateOut.class, "w-1");
        when(patched.enabled()).thenReturn(false);
        when(skillTemplates.create(any())).thenReturn(created);
        when(skillTemplates.get("w-1")).thenReturn(Optional.of(created), Optional.empty());
        when(skillTemplates.listTemplates(any())).thenReturn(Map.of("items", List.of(created), "total", 1));
        when(skillTemplates.update(eq("w-1"), any(SkillPrebuiltTemplateUpdateBody.class)))
            .thenReturn(Optional.of(patched));
        when(skillTemplates.delete("w-1")).thenReturn(true);

        // When / Then
        mvc.perform(json(post(BASE + "/skill-prebuilt-templates"), body))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("w-1"))
            .andExpect(jsonPath("$.data.template_name").value("Sales weather skill"));
        mvc.perform(admin(get(BASE + "/skill-prebuilt-templates/w-1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("w-1"));
        mvc.perform(admin(get(BASE + "/skill-prebuilt-templates").param("page", "1").param("page_size", "50")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.items[0].template_id").value("w-1"));
        mvc.perform(json(patch(BASE + "/skill-prebuilt-templates/w-1"), "{\"enabled\":false}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.enabled").value(false));
        mvc.perform(admin(delete(BASE + "/skill-prebuilt-templates/w-1")))
            .andExpect(status().isOk())
            .andExpect(content().json(
                "{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true,\"template_id\":\"w-1\"}}", true));
        mvc.perform(admin(get(BASE + "/skill-prebuilt-templates/w-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail.code").value("skill_prebuilt_template_not_found"));
    }

    @Test
    void skillPrebuiltTemplate_getAndDeleteMissing_useLocalizedNotFound() throws Exception {
        // Given
        when(skillTemplates.get("w-1")).thenReturn(Optional.empty());
        when(skillTemplates.delete("w-1")).thenReturn(false);
        when(skillTemplates.delete("w-2")).thenReturn(true);
        SkillPrebuiltTemplateOut skill = out(SkillPrebuiltTemplateOut.class, "w-2");
        when(skillTemplates.get("w-2")).thenReturn(Optional.of(skill));

        // When / Then
        mvc.perform(admin(get(BASE + "/skill-prebuilt-templates/w-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail.code").value("skill_prebuilt_template_not_found"));
        mvc.perform(admin(delete(BASE + "/skill-prebuilt-templates/w-1")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.detail.code").value("skill_prebuilt_template_not_found"));
        mvc.perform(admin(get(BASE + "/skill-prebuilt-templates/w-2")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.template_id").value("w-2"));
        mvc.perform(admin(delete(BASE + "/skill-prebuilt-templates/w-2")))
            .andExpect(status().isOk())
            .andExpect(content().json(
                "{\"code\":200,\"message\":\"success\",\"data\":{\"deleted\":true,\"template_id\":\"w-2\"}}", true));
    }
}
