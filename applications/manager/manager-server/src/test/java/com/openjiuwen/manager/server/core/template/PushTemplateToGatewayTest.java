/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import com.openjiuwen.manager.server.core.template.GatewayPushFixture.Call;
import com.openjiuwen.manager.server.models.JidTemplateRefModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Tests of {@link PushTemplateToGateway}.
 *
 * <p>Ports {@code test_agent_template_dispatch.py::test_gateway_receives_only_template_configuration},
 * {@code test_agent_template_delete_guard.py::test_rebuild_counts_agent_template_once_for_multiple_resources} and
 * {@code ::test_agent_template_gateway_payload_omits_reference_count}, and {@code test_template_disable_guard.py}
 * ({@code assert_template_not_referenced}). The Python {@code manager_api} harness is replaced by a temporary SQLite
 * database and a recording {@code gateway_request} stand-in; the HTTP-router cases of those files are covered by the
 * router tests.
 *
 * @since 2026-12-18
 */
class PushTemplateToGatewayTest {
    private static final String JID = "gateway-1";

    private static final String JID_TEMPLATE_REF = JidTemplateRefModels.JID_TEMPLATE_REF_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private DbHandler handler;

    private final List<Call> calls = new ArrayList<>();

    @BeforeEach
    void setUp() {
        handler = GatewayPushFixture.open(tmp);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private PushTemplateToGateway push(Set<String> reachable) {
        return new PushTemplateToGateway(GatewayPushFixture.recordingClient(calls),
                GatewayPushFixture.reachableEndpoint(reachable), GatewayPushFixture.mapper(), GatewayPushFixture.CLOCK);
    }

    private Map<String, Integer> refCountsBySlot(String clusterId) {
        Map<String, Integer> counts = new HashMap<>();
        for (Map<String, Object> row : handler.listRecords(JID_TEMPLATE_REF, Map.of("cluster_id", clusterId), 20, 0)) {
            counts.put(String.valueOf(row.get("slot")), ((Number) row.get("ref_count")).intValue());
        }
        return counts;
    }

    @ParameterizedTest
    @ValueSource(strings = {"bulk", "upsert", "patch"})
    void gatewayPush_agentTemplate_sendsOnlyTemplateConfigurationToEveryGateway(String mode) {
        // Given: an agent template with custom data granted on two Gateways
        Map<String, Object> custom = Map.of("custom_config", List.of(Map.of("region", "west")));
        GatewayPushFixture.insertAgentTemplate(handler, "config-1", null, custom);
        Set<String> expected = Set.of("gateway-a", "gateway-b");
        int n = 0;
        for (String gatewayId : expected) {
            GatewayPushFixture.grant(handler, gatewayId, "resource-" + n++, "config-1");
        }
        PushTemplateToGateway push = push(expected);

        // When
        if ("patch".equals(mode)) {
            push.updateTemplateOnReferencingGateways(handler, PushTemplateToGateway.AGENT_TEMPLATES_KIND, "config-1",
                    Map.of("data", custom));
        } else {
            for (String gatewayId : expected) {
                if ("bulk".equals(mode)) {
                    push.syncReferencedTemplatesToGateway(handler, gatewayId);
                } else {
                    push.upsertAgentTemplateOnGateway(handler, gatewayId, "config-1");
                }
            }
        }

        // Then: every Gateway received the agent template, carrying exactly the template data
        List<Call> agentCalls = calls.stream().filter(c -> c.path().contains("/agent-templates")).toList();
        assertThat(agentCalls.stream().map(Call::clusterId).collect(Collectors.toSet())).isEqualTo(expected);
        assertThat(agentCalls).allSatisfy(c -> assertThat(c.payload().get("data")).isEqualTo(custom));
        if ("patch".equals(mode)) {
            assertThat(agentCalls).allSatisfy(c -> {
                assertThat(c.method()).isEqualTo("PATCH");
                assertThat(c.path()).isEqualTo("/api/v1/agent-templates/config-1");
            });
        } else {
            assertThat(agentCalls).allSatisfy(c -> {
                assertThat(c.method()).isEqualTo("POST");
                assertThat(c.path()).isEqualTo("/api/v1/agent-templates");
            });
        }
    }

    @Test
    void updateTemplateOnReferencingGateways_unreachableGateway_isSkipped() {
        // Given: the template is bound on two Gateways but only one reported an endpoint
        GatewayPushFixture.insertAgentTemplate(handler, "config-1", null, null);
        GatewayPushFixture.grant(handler, "gateway-a", "resource-a", "config-1");
        GatewayPushFixture.grant(handler, "gateway-b", "resource-b", "config-1");

        // When
        push(Set.of("gateway-b")).updateTemplateOnReferencingGateways(handler,
                PushTemplateToGateway.AGENT_TEMPLATES_KIND, "config-1", Map.of("template_name", "renamed"));

        // Then
        assertThat(calls).extracting(Call::clusterId).containsExactly("gateway-b");
    }

    @Test
    void rebuildJidTemplateRefForGateway_templateBoundTwice_countsTemplateOnce() {
        // Given: the same agent template (referencing one skill) bound to two Agent resources of one instance
        GatewayPushFixture.insertSkill(handler, "skill-tpl-1");
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", Map.of("skill_prebuilt", List.of("skill-tpl-1")),
                null);
        GatewayPushFixture.grant(handler, JID, "resource-1", "agent-1");
        GatewayPushFixture.grant(handler, JID, "resource-2", "agent-1");

        // When
        push(Set.of()).rebuildJidTemplateRefForGateway(handler, JID);

        // Then
        assertThat(refCountsBySlot(JID)).containsEntry("skill_prebuilt", 1);
    }

    @Test
    void syncReferencedTemplatesToGateway_agentTemplate_payloadOmitsReferenceCount() {
        // Given
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", null, null);
        GatewayPushFixture.grant(handler, JID, "resource-1", "agent-1");

        // When
        Map<String, Map<String, Object>> results = push(Set.of(JID)).syncReferencedTemplatesToGateway(handler, JID);

        // Then: reference_count is a Manager UI field and never reaches the Gateway
        List<Map<String, Object>> payloads = calls.stream()
                .filter(c -> "/api/v1/agent-templates".equals(c.path())).map(Call::payload).toList();
        assertThat(payloads).isNotEmpty();
        assertThat(payloads).allSatisfy(p -> assertThat(p).doesNotContainKeys("reference_count", "id",
                "created_at", "updated_at"));
        assertThat(results.keySet()).containsExactlyElementsOf(PushTemplateToGateway.TEMPLATE_KIND_ORDER);
        assertThat(results.get("model_templates")).containsEntry("success_flag", true)
                .containsEntry("result", Map.of("synced", 0)).containsEntry("transport", "http");
    }

    @Test
    void syncGatewayTemplatesAfterTemplateRefChange_addThenRemove_createsAndDeletesWithRefCount() {
        // Given
        GatewayPushFixture.insertSkill(handler, "skill-tpl-1");
        PushTemplateToGateway push = push(Set.of(JID));
        Map<String, Object> withSkill = Map.of("skill_prebuilt", List.of("skill-tpl-1"));

        // When: the reference is added
        push.syncGatewayTemplatesAfterTemplateRefChange(handler, JID, Map.of(), withSkill);

        // Then: the skill is created on the Gateway and counted once
        assertThat(calls).singleElement().satisfies(c -> {
            assertThat(c.method()).isEqualTo("POST");
            assertThat(c.path()).isEqualTo("/api/v1/skill-prebuilt-templates");
            assertThat(c.payload()).containsEntry("template_id", "skill-tpl-1")
                    .doesNotContainKeys("id", "created_at", "updated_at", "reference_count");
        });
        assertThat(refCountsBySlot(JID)).containsEntry("skill_prebuilt", 1);

        // When: the reference is removed
        calls.clear();
        push.syncGatewayTemplatesAfterTemplateRefChange(handler, JID, withSkill, Map.of());

        // Then
        assertThat(calls).singleElement().satisfies(c -> {
            assertThat(c.method()).isEqualTo("DELETE");
            assertThat(c.path()).isEqualTo("/api/v1/skill-prebuilt-templates/skill-tpl-1");
            assertThat(c.payload()).isEmpty();
        });
        assertThat(refCountsBySlot(JID)).doesNotContainKey("skill_prebuilt");
    }

    @Test
    void assertTemplateNotReferenced_referencedOnDisable_throwsTemplateInUse() {
        // Given: two references
        PushTemplateToGateway push = spy(push(Set.of()));
        doReturn(2).when(push).countConfigEffectivePolicyReferencesForTemplate(any(), anyString(), anyString());

        // When / Then
        assertThatThrownBy(() -> push.assertTemplateNotReferenced(null, "tpl-1", "model_templates", "disable"))
                .isInstanceOfSatisfying(TemplateInUseError.class, exc -> {
                    assertThat(exc.getCode()).isEqualTo("agent_templates_referenced");
                    assertThat(exc.getCount()).isEqualTo(2);
                })
                .hasMessageContaining("cannot disable template");
    }

    @Test
    void assertTemplateNotReferenced_unused_passes() {
        // Given: no references
        PushTemplateToGateway push = spy(push(Set.of()));
        doReturn(0).when(push).countConfigEffectivePolicyReferencesForTemplate(any(), anyString(), anyString());

        // When / Then
        assertThatCode(() -> push.assertTemplateNotReferenced(null, "tpl-1", "model_templates", "disable"))
                .doesNotThrowAnyException();
    }

    @Test
    void assertAgentTemplateDeletable_boundTwice_throwsWithAgentReferenceMessage() {
        // Given
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", null, null);
        GatewayPushFixture.grant(handler, JID, "resource-1", "agent-1");
        GatewayPushFixture.grant(handler, JID, "resource-2", "agent-1");

        // When / Then
        assertThatThrownBy(() -> push(Set.of()).assertAgentTemplateDeletable(handler, "agent-1"))
                .isInstanceOf(TemplateInUseError.class)
                .hasMessageContaining("cannot delete template: 2 agent reference(s) exist")
                .hasMessageContaining("remove references from agent first");
        assertThat(push(Set.of()).countAgentReferenceCounts(handler)).isEqualTo(Map.of("agent-1", 2));
    }

    @Test
    void extractLiteralTemplateIdsFromRef_orFallbackAndMappings_keepsLiteralsOnly() {
        // Given / When / Then
        assertThat(PushTemplateToGateway.extractLiteralTemplateIdsFromRef(
                "${user::model} OR tpl-a or ${group::x} or tpl-b")).containsExactlyInAnyOrder("tpl-a", "tpl-b");
        assertThat(PushTemplateToGateway.extractLiteralTemplateIdsFromRef("  ")).isEmpty();
    }

    @Test
    void collectReferencedTemplateIdsForGateway_unknownKind_throwsPythonMessage() {
        // Given / When / Then
        assertThatThrownBy(() -> push(Set.of()).collectReferencedTemplateIdsForGateway(handler, JID, "bogus"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("unknown template kind 'bogus'; expected one of ['a2a_access_policies', ")
                .hasMessageEndingWith("'source_config_templates']");
    }
}
