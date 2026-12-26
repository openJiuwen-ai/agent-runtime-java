/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.template.GatewayPushFixture.Call;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.JidTemplateRefModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests of {@link PushAgentTemplateToGateway}.
 *
 * <p>Ports {@code test_a2a_template_routers.py::test_instance_binding_pushes_a2a_dependencies_before_agent} (rows
 * created directly instead of through the routers) and pins the Python behaviour of the resource payload, the
 * bulk sync failure bookkeeping and the best-effort unload.
 *
 * @since 2026-12-18
 */
class PushAgentTemplateToGatewayTest {
    private static final String JID = "gateway-1";

    @TempDir
    Path tmp;

    private DbHandler handler;

    private final List<Call> calls = new ArrayList<>();

    private Client client;

    private PushAgentTemplateToGateway agentPush;

    @BeforeEach
    void setUp() {
        handler = GatewayPushFixture.open(tmp);
        client = GatewayPushFixture.recordingClient(calls);
        PushTemplateToGateway templatePush = new PushTemplateToGateway(client,
                GatewayPushFixture.reachableEndpoint(Set.of(JID)), GatewayPushFixture.mapper(),
                GatewayPushFixture.CLOCK);
        agentPush = new PushAgentTemplateToGateway(templatePush, client);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private void insertOutbound(String templateId) {
        OffsetDateTime now = OffsetDateTime.now(GatewayPushFixture.CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", "Weather Agent");
        row.put("source_url", "https://agents.example.com");
        row.put("card_path", "/.well-known/agent-card.json");
        row.put("agent_card", Map.of("name", "Weather Agent"));
        row.put("card_fingerprint", "sha256:test");
        row.put("card_revision", 1);
        row.put("selected_interface", Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0",
                "url", "https://agents.example.com/a2a"));
        row.put("credential", "");
        row.put("connect_timeout_seconds", 10.0);
        row.put("sync_wait_seconds", 120.0);
        row.put("enabled", true);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName(), row);
    }

    private void insertPolicy(String policyId, String mode, List<String> members) {
        OffsetDateTime now = OffsetDateTime.now(GatewayPushFixture.CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("policy_id", policyId);
        row.put("policy_name", "Binding policy");
        row.put("mode", mode);
        row.put("member_template_ids", members);
        row.put("enabled", true);
        row.put("revision", 1);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF.tableName(), row);
    }

    private List<String> postPaths() {
        return calls.stream().filter(c -> "POST".equals(c.method())).map(Call::path).toList();
    }

    @Test
    void syncAgentResourceToGateway_firstBinding_pushesA2aDependenciesBeforeAgent() {
        // Given: an allowlist policy admitting one outbound agent, referenced by the agent template
        insertOutbound("outbound-1");
        insertPolicy("policy-1", "allowlist", List.of("outbound-1"));
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1",
                Map.of("a2a_access_policy", List.of("policy-1")), null);
        Map<String, Object> resourcePayload = new LinkedHashMap<>();
        resourcePayload.put("resource_id", "resource-binding");
        resourcePayload.put("ref_template_id", "agent-1");
        resourcePayload.put("enabled", true);

        // When
        agentPush.syncAgentResourceToGateway(handler, "gateway-binding", "resource-binding", "agent-1", true,
                resourcePayload);

        // Then: outbound < policy < agent template < resource
        List<String> paths = postPaths();
        assertThat(paths.indexOf("/api/v1/a2a-outbound-templates"))
                .isGreaterThanOrEqualTo(0)
                .isLessThan(paths.indexOf("/api/v1/a2a-access-policies"));
        assertThat(paths.indexOf("/api/v1/a2a-access-policies"))
                .isLessThan(paths.indexOf("/api/v1/agent-templates"));
        assertThat(paths.indexOf("/api/v1/agent-templates"))
                .isLessThan(paths.indexOf("/api/v1/instance-agent-resources"));
        Call outbound = calls.get(paths.indexOf("/api/v1/a2a-outbound-templates"));
        assertThat(outbound.payload().get("credential")).isEqualTo(Map.of("operation", "clear"));
        assertThat(outbound.payload()).containsKey("updated_at");
        assertThat(((Map<?, ?>) outbound.payload().get("data")).get("network_policy")).isEqualTo(Map.of(
                "allow_http", false, "allow_private_network", false, "allow_public_http", false));
        assertThat(calls.get(paths.indexOf("/api/v1/instance-agent-resources")).payload())
                .isEqualTo(resourcePayload);
        // and the policy + projection are booked in jid_template_ref
        List<Map<String, Object>> refs = handler.listRecords(
                JidTemplateRefModels.JID_TEMPLATE_REF_TABLE_DEF.tableName(), Map.of("cluster_id", "gateway-binding"),
                20, 0);
        assertThat(refs).extracting(r -> r.get("slot") + ":" + r.get("template_id"))
                .containsExactlyInAnyOrder("a2a_access_policy:policy-1", "a2a_outbound_projection:outbound-1");
    }

    @Test
    void syncAgentResourceToGateway_missingTemplate_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> agentPush.syncAgentResourceToGateway(handler, JID, "resource-1", "missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("agent_template not found: missing");
        assertThatThrownBy(() -> agentPush.syncAgentResourceToGateway(handler, JID, " ", "missing"))
                .hasMessage("cluster_id, template_id and resource_id are required");
        assertThat(calls).isEmpty();
    }

    @Test
    void syncAgentResourceToGateway_noPayload_buildsResourcePayloadFromRows() {
        // Given: the grant row already exists
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", null, null);
        GatewayPushFixture.grant(handler, JID, "resource-1", "agent-1");

        // When
        agentPush.syncAgentResourceToGateway(handler, JID, "resource-1", "agent-1");

        // Then
        Call resource = calls.get(calls.size() - 1);
        assertThat(resource.path()).isEqualTo("/api/v1/instance-agent-resources");
        assertThat(new ArrayList<>(resource.payload().keySet())).containsExactly("resource_id", "ref_template_id",
                "resource_name", "resource_desc", "match_expr", "granted_by", "enabled", "expires_at", "data");
        assertThat(resource.payload()).containsEntry("resource_id", "resource-1")
                .containsEntry("ref_template_id", "agent-1")
                .containsEntry("match_expr", List.of())
                .containsEntry("enabled", true)
                .containsEntry("expires_at", null);
    }

    @Test
    void buildAgentResourceGatewayPayload_defaults_matchPython() {
        // Given / When
        Map<String, Object> payload = PushAgentTemplateToGateway.buildAgentResourceGatewayPayload(" r-1 ", " t-1 ",
                "name", null, null, null, null, null, null);

        // Then: None match_expr becomes [], bool(None) is False, ids are stripped
        assertThat(payload).containsEntry("resource_id", "r-1").containsEntry("ref_template_id", "t-1")
                .containsEntry("match_expr", List.of()).containsEntry("enabled", false);
    }

    @Test
    void pushAgentResourcesSyncToGateway_missingTemplateRow_skipsItsResourcesAndReportsFailure() {
        // Given: one healthy binding and one binding to a template row that no longer exists
        GatewayPushFixture.insertAgentTemplate(handler, "agent-ok", null, null);
        GatewayPushFixture.grant(handler, JID, "resource-ok", "agent-ok");
        GatewayPushFixture.grant(handler, JID, "resource-dangling", "agent-gone");

        // When
        Map<String, Object> result = agentPush.pushAgentResourcesSyncToGateway(handler, JID);

        // Then
        assertThat(result).containsEntry("success_flag", false).containsEntry("transport", "http");
        assertThat(result.get("result")).isEqualTo(Map.of("agent_templates", 1, "agent_resources", 1,
                "failed", Map.of("agent-gone", "agent template row not found")));
        assertThat(calls).filteredOn(c -> c.path().equals("/api/v1/instance-agent-resources"))
                .singleElement().satisfies(c -> assertThat(c.payload()).containsEntry("resource_id", "resource-ok"));
    }

    @Test
    void unloadAgentTemplateIfUnreferenced_gatewayNotFound_isBestEffort() {
        // Given: the Gateway answers 404 on delete
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", null, null);
        when(client.gatewayRequest(eq(JID), eq("DELETE"), anyString(), anyMap()))
                .thenThrow(new IllegalArgumentException("gateway HTTP push rejected status=404 detail='x'"));

        // When / Then: no exception escapes
        assertThatCode(() -> agentPush.unloadAgentTemplateIfUnreferenced(handler, JID, "agent-1"))
                .doesNotThrowAnyException();
    }

    @Test
    void deleteAgentResourceFromGateway_lastResource_deletesResourceThenTemplate() {
        // Given: the resource row is already gone, no other resource uses the template
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", null, null);

        // When
        agentPush.deleteAgentResourceFromGateway(handler, JID, "resource-1", "agent-1");

        // Then
        assertThat(calls).extracting(c -> c.method() + " " + c.path()).containsExactly(
                "DELETE /api/v1/instance-agent-resources/resource-1",
                "DELETE /api/v1/agent-templates/agent-1");
    }

    @Test
    void unloadAgentTemplateIfUnreferenced_stillReferenced_keepsTemplate() {
        // Given
        GatewayPushFixture.insertAgentTemplate(handler, "agent-1", null, null);
        GatewayPushFixture.grant(handler, JID, "resource-1", "agent-1");

        // When
        agentPush.unloadAgentTemplateIfUnreferenced(handler, JID, "agent-1");

        // Then
        assertThat(calls).isEmpty();
    }
}
