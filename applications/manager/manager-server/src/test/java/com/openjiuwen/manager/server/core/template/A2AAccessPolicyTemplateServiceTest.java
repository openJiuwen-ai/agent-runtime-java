/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateOut;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateUpdateBody;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests of manager_server/core/template/a2a_access_policy_template.py (no dedicated Python unit test exists; the
 * cases follow the Python source): member validation, revision bump, the sync payload pushed to gateways and the
 * agent-template reference guard on delete. The service-level cases of
 * tests/unit_tests/manager/test_a2a_template_routers.py (test_a2a_policy_validates_members_revisions_...,
 * test_a2a_policy_update_rejects_unknown_member_..., test_a2a_policy_empty_modes_disabled_state_and_reference_count)
 * are ported here without the HTTP harness.
 *
 * @since 2026-12-18
 */
class A2AAccessPolicyTemplateServiceTest {
    private static final String TABLE = "a2a_access_policy_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> policyRow() {
        return map("id", 1L, "policy_id", "pol-1", "policy_name", "p", "description", null, "mode", "allowlist",
                "member_template_ids", "[\"a2a-1\", \"\"]", "enabled", 1, "revision", 3, "data", "x",
                "created_at", null, "updated_at", null);
    }

    @Test
    void rowToOut_jsonStringMembers_parsedAndFiltered() {
        // Given / When
        A2AAccessPolicyTemplateOut out = A2aAccessPolicyTemplate.rowToOut(policyRow());

        // Then: empty ids dropped, non-dict data becomes null, integer enabled becomes a boolean
        assertThat(out.memberTemplateIds()).containsExactly("a2a-1");
        assertThat(out.data()).isNull();
        assertThat(out.enabled()).isTrue();
    }

    @Test
    void rowToSync_row_dropsIdCreatedAtAndReferenceCount() {
        // Given / When
        Map<String, Object> sync = A2aAccessPolicyTemplate.rowToSync(policyRow());

        // Then
        assertThat(sync).doesNotContainKeys("id", "created_at", "reference_count")
                .containsEntry("policy_id", "pol-1").containsEntry("revision", 3).containsKey("updated_at");
    }

    @Test
    void create_unknownMembers_rejected() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed("a2a_outbound_template", map("template_id", "a2a-1"));
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.create(A2AAccessPolicyTemplateCreateBody.modelValidate(map(
                "policy_name", "p", "mode", "allowlist", "member_template_ids", List.of("a2a-1", "x", "y")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unknown a2a outbound template ids: x, y");
        assertThat(handler.created).isEmpty();
    }

    @Test
    void create_validMembers_storesRevisionOne() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed("a2a_outbound_template", map("template_id", "a2a-1"));
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When
        A2AAccessPolicyTemplateOut out = service.create(A2AAccessPolicyTemplateCreateBody.modelValidate(map(
                "policy_name", "p", "mode", "denylist", "member_template_ids", List.of("a2a-1"))));

        // Then
        assertThat(out.revision()).isEqualTo(1);
        assertThat(handler.created.get(0).payload()).containsEntry("mode", "denylist").containsKey("policy_id");
    }

    @Test
    void update_changedName_bumpsRevisionThenSyncsAndReconciles() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, policyRow());
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When
        A2AAccessPolicyTemplateOut out = service.update("pol-1",
                A2AAccessPolicyTemplateUpdateBody.modelValidate(map("policy_name", "p2"))).orElseThrow();

        // Then
        assertThat(out.revision()).isEqualTo(4);
        assertThat(handler.updated.get(0).payload()).containsEntry("revision", 4L);
        InOrder order = inOrder(push);
        order.verify(push).updateTemplateOnReferencingGateways(eq(handler), eq("a2a_access_policies"), eq("pol-1"),
                argThat(payload -> !payload.containsKey("policy_id")
                        && "p2".equals(payload.get("policy_name")) && !payload.containsKey("id")));
        order.verify(push).reconcileA2aProjectionOnReferencingGateways(handler, "pol-1");
    }

    @Test
    void delete_referencedByAgentTemplate_rejected() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, policyRow())
                .seed("agent_template", map("template_id", "agent-1",
                        "template_ref", map("a2a_access_policy", List.of("pol-1"))));
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.delete("pol-1"))
                .hasMessage("a2a access policy is referenced by an agent template");
        verify(push, never()).deleteTemplateOnReferencingGateways(any(), anyString(), anyString());
        assertThat(handler.deleted).isEmpty();
    }

    @Test
    void delete_unreferenced_deletesGatewayThenRow() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, policyRow());
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When / Then
        assertThat(service.delete("pol-1")).isTrue();
        verify(push).deleteTemplateOnReferencingGateways(handler, "a2a_access_policies", "pol-1");
        assertThat(service.delete("pol-1")).isFalse();
    }

    @Test
    void create_duplicateMembers_storedOnce() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed("a2a_outbound_template", map("template_id", "a2a-1"));
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When
        A2AAccessPolicyTemplateOut out = service.create(A2AAccessPolicyTemplateCreateBody.modelValidate(map(
                "policy_name", "Production allowlist", "mode", "allowlist",
                "member_template_ids", List.of("a2a-1", "a2a-1"))));

        // Then
        assertThat(out.memberTemplateIds()).containsExactly("a2a-1");
        assertThat(out.revision()).isEqualTo(1);
    }

    @Test
    void update_unknownMember_rejectedBeforeWrite() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, policyRow());
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("pol-1", A2AAccessPolicyTemplateUpdateBody.modelValidate(
                map("member_template_ids", List.of("missing-template")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unknown a2a outbound template ids: missing-template");
        assertThat(handler.updated).isEmpty();
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), any());
    }

    @Test
    void create_emptyMembersDisabled_keptEmptyAndDisabled() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When
        A2AAccessPolicyTemplateOut allowlist = service.create(A2AAccessPolicyTemplateCreateBody.modelValidate(map(
                "policy_name", "Deny all", "mode", "allowlist", "member_template_ids", List.of())));
        A2AAccessPolicyTemplateOut denylist = service.create(A2AAccessPolicyTemplateCreateBody.modelValidate(map(
                "policy_name", "Disabled policy", "mode", "denylist", "member_template_ids", List.of(),
                "enabled", false)));

        // Then
        assertThat(allowlist.memberTemplateIds()).isEmpty();
        assertThat(denylist.memberTemplateIds()).isEmpty();
        assertThat(denylist.enabled()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void getAndList_referencedPolicy_reportReferenceCount() {
        // Given: one agent template references the policy through its a2a_access_policy slot
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, policyRow());
        when(push.countAgentTemplateReferenceCounts(eq(handler), any(Set.class)))
                .thenReturn(Map.of("pol-1", 1));
        A2AAccessPolicyTemplateService service = new A2AAccessPolicyTemplateService(handler, push);

        // When
        A2AAccessPolicyTemplateOut detail = service.get("pol-1").orElseThrow();
        Map<String, Object> listed = service.listTemplates(A2AAccessPolicyTemplateListQuery.modelValidate(map()));

        // Then
        assertThat(detail.referenceCount()).isEqualTo(1);
        List<Map<String, Object>> items = (List<Map<String, Object>>) listed.get("items");
        assertThat(items).singleElement().satisfies(item ->
                assertThat(item).containsEntry("policy_id", "pol-1").containsEntry("reference_count", 1));
        verify(push, atLeastOnce()).countAgentTemplateReferenceCounts(
                handler, Set.of("a2a_access_policy"));
    }
}
