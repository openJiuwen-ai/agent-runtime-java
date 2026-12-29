/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Tests for {@link TeamSwarmflowPolicyService} (port of the service tests of
 * tests/unit_tests/manager/test_team_swarmflow_policy.py): push to the Gateway first, then write the Manager
 * table; the agent-cap relation is enforced only when this request changes the two caps. The {@code SwarmflowConfig}
 * schema tests of that file belong to the schemas package and are not ported here.
 *
 * @since 2026-12-18
 */
class TeamSwarmflowPolicyServiceTest {
    private static final String TABLE = "team_swarmflow_policy";

    private DbHandler handler;

    private Client client;

    private TeamSwarmflowPolicyService svc;

    private final List<String> order = new ArrayList<>();

    @BeforeEach
    void setUp() {
        handler = mock(DbHandler.class);
        client = mock(Client.class);
        svc = new TeamSwarmflowPolicyService(handler, client);
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.empty());
    }

    private static Map<String, Object> swarmflow() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allowed", false);
        out.put("default_enabled", true);
        out.put("max_workflows", 2);
        out.put("agents_per_run", 3);
        out.put("max_agents_total", 4);
        out.put("swarmflow_budget", 1000);
        return out;
    }

    private static Map<String, Object> caps(Object agentsPerRun, Object maxAgentsTotal) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allowed", true);
        out.put("default_enabled", false);
        out.put("max_workflows", 16);
        out.put("agents_per_run", agentsPerRun);
        out.put("max_agents_total", maxAgentsTotal);
        return out;
    }

    private Map<String, Object> upsert(String policyId, Object matchExpr, long priority, Map<String, Object> flow) {
        return svc.upsert("cluster_01", policyId, null, null, matchExpr, priority, flow, true, null);
    }

    private void existing(Map<String, Object> flow, String clusterId) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", clusterId);
        row.put("policy_id", "p1");
        row.put("swarmflow", flow);
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));
        when(handler.update(eq(TABLE), anyMap(), anyMap()))
                .thenAnswer(inv -> Optional.of(new HashMap<String, Object>(inv.getArgument(2))));
    }

    private void gatewayOk() {
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
            order.add("gateway");
            return Map.of("success_flag", true);
        });
    }

    private void verifyNoWrites() {
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
        verify(handler, never()).create(anyString(), anyMap());
        verify(handler, never()).update(anyString(), anyMap(), anyMap());
    }

    @Test
    void upsert_newPolicy_pushesGatewayBeforeManagerWrite() {
        // Given
        gatewayOk();
        when(handler.create(eq(TABLE), anyMap())).thenAnswer(inv -> {
            order.add("create");
            return new HashMap<String, Object>(inv.getArgument(1));
        });

        // When
        Map<String, Object> result = svc.upsert("cluster_01", null, "\u96c6\u7fa4\u9ed8\u8ba4\u653e\u5f00",
                "\u6d4b\u8bd5\u63cf\u8ff0", "group_id == 'g_sales'", 10, swarmflow(), true, null);

        // Then
        assertThat(order).containsExactly("gateway", "create");
        assertThat(result.get("cluster_id")).isEqualTo("cluster_01");
        assertThat(result.get("swarmflow")).isEqualTo(swarmflow());
        assertThat(result.get("enabled")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(client).gatewayRequest(eq("cluster_01"), eq("PUT"), eq("/api/v1/team-swarmflow/policies"),
                body.capture());
        // The push body has no cluster_id (the Gateway is the cluster boundary); swarmflow is sent as one JSON.
        assertThat(body.getValue()).doesNotContainKey("cluster_id");
        assertThat(body.getValue().get("swarmflow")).isEqualTo(swarmflow());
        assertThat(body.getValue().get("priority")).isEqualTo(10L);
    }

    @Test
    void upsert_noneSwarmflowPayload_isStoredAsNull() {
        // Given
        gatewayOk();
        when(handler.create(eq(TABLE), anyMap())).thenAnswer(inv -> new HashMap<String, Object>(inv.getArgument(1)));

        // When
        Map<String, Object> result = upsert(null, null, 0, null);
        Map<String, Object> empty = upsert(null, null, 0, Map.of());

        // Then
        assertThat(result.get("swarmflow")).isNull();
        assertThat(empty.get("swarmflow")).isNull();
        assertThat(result.get("match_expr")).isEqualTo(List.of());
        assertThat(result.get("policy_name")).isEqualTo("team-swarmflow");
    }

    @Test
    void upsert_invalidMatchExpr_isRejectedBeforeGateway() {
        assertThatThrownBy(() -> upsert(null, "service_id == 'x'", 0, swarmflow()))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoWrites();
    }

    @Test
    void upsert_gatewayFails_doesNotWriteManager() {
        // Given
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("down"));

        // When / Then
        assertThatThrownBy(() -> upsert(null, null, 0, swarmflow()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("failed to sync to gateway: down");
        verify(handler, never()).create(anyString(), anyMap());
        verify(handler, never()).update(anyString(), anyMap(), anyMap());
    }

    @Test
    void upsert_crossClusterPolicyId_isRejectedBeforeGateway() {
        // Given
        existing(null, "cluster_other");

        // When / Then: ownership is checked before the push so no policy is left on the wrong Gateway
        assertThatThrownBy(() -> upsert("p1", null, 0, swarmflow()))
                .hasMessage("policy does not belong to this cluster");
        verifyNoWrites();
    }

    @Test
    void delete_existingPolicy_pushesGatewayBeforeManagerDelete() {
        // Given
        Map<String, Object> row = Map.of("cluster_id", "cluster_01", "policy_id", "p1");
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));
        when(handler.delete(eq(TABLE), anyMap())).thenAnswer(inv -> order.add("delete"));
        gatewayOk();

        // When
        svc.delete("p1", "cluster_01");

        // Then
        assertThat(order).containsExactly("gateway", "delete");
        verify(client).gatewayRequest("cluster_01", "DELETE", "/api/v1/team-swarmflow/policies/p1", Map.of());
    }

    @Test
    void delete_missingOrOtherCluster_noOpOrNotFound() {
        // Given: missing -> silent no-op (unlike team quota), other cluster -> "policy not found"
        svc.delete("missing", "cluster_01");
        when(handler.get(eq(TABLE), anyMap()))
                .thenReturn(Optional.of(Map.of("cluster_id", "cluster_other", "policy_id", "p1")));

        // When / Then
        assertThatThrownBy(() -> svc.delete("p1", "cluster_01")).hasMessage("policy not found");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
        verify(handler, never()).delete(anyString(), anyMap());
    }

    @Test
    void upsert_newPolicyExceedingTotal_isRejected() {
        assertThatThrownBy(() -> upsert(null, null, 0, caps(64, 32)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("agents_per_run must not exceed max_agents_total");
        verifyNoWrites();
    }

    @Test
    void upsert_legacyViolatingPairUnchanged_isAllowed() {
        // Given: a stored pair valid under the old schema (64/32) sent back as is (enable toggle)
        existing(caps(64, 32), "cluster_01");
        gatewayOk();

        // When
        Map<String, Object> result = upsert("p1", null, 0, caps(64, 32));

        // Then
        assertThat(((Map<?, ?>) result.get("swarmflow")).get("agents_per_run")).isEqualTo(64);
        assertThat(((Map<?, ?>) result.get("swarmflow")).get("max_agents_total")).isEqualTo(32);
    }

    @Test
    void upsert_changedPairStillExceedingTotal_isRejected() {
        // Given
        existing(caps(64, 32), "cluster_01");

        // When / Then
        assertThatThrownBy(() -> upsert("p1", null, 0, caps(100, 32)))
                .hasMessage("agents_per_run must not exceed max_agents_total");
        verifyNoWrites();
    }

    @Test
    void upsert_legacyNullRowToggle_isAllowed() {
        // Given: legacy explicit nulls normalise to 8/32, which the router sends back
        Map<String, Object> legacy = caps(null, null);
        legacy.put("swarmflow_budget", null);
        existing(legacy, "cluster_01");
        gatewayOk();
        Map<String, Object> sent = caps(8, 32);
        sent.put("swarmflow_budget", null);

        // When
        Map<String, Object> result = upsert("p1", null, 0, sent);

        // Then
        assertThat(((Map<?, ?>) result.get("swarmflow")).get("agents_per_run")).isEqualTo(8);
        assertThat(((Map<?, ?>) result.get("swarmflow")).get("max_agents_total")).isEqualTo(32);
    }

    @Test
    void upsert_legacyHalfNullRowToggle_isAllowed() {
        // Given: only the per-run cap was stored; the total falls back to 32 and matches the request
        existing(caps(64, null), "cluster_01");
        gatewayOk();

        // When
        Map<String, Object> result = upsert("p1", null, 0, caps(64, 32));

        // Then
        assertThat(((Map<?, ?>) result.get("swarmflow")).get("agents_per_run")).isEqualTo(64);
        assertThat(((Map<?, ?>) result.get("swarmflow")).get("max_agents_total")).isEqualTo(32);
    }

    @Test
    void upsert_legacyRowWithUnknownKey_enforcesRelation() {
        // Given: a stored dict that no longer validates (unknown key) has no effective caps
        Map<String, Object> legacy = caps(64, 32);
        legacy.put("retired_key", 1);
        existing(legacy, "cluster_01");

        // When / Then
        assertThatThrownBy(() -> upsert("p1", null, 0, caps(64, 32)))
                .hasMessage("agents_per_run must not exceed max_agents_total");
    }

    @Test
    void listPolicies_rows_sortedByPriorityDescending() {
        // Given
        Map<String, Object> low = new HashMap<>(Map.of("policy_id", "low", "priority", 1, "swarmflow", "bad"));
        Map<String, Object> high = new HashMap<>(Map.of("policy_id", "high", "priority", 9));
        when(handler.listRecords(TABLE, Map.of("cluster_id", "c1"), 500, 0)).thenReturn(List.of(low, high));

        // When
        Map<String, Object> out = svc.listPolicies(" c1 ");

        // Then
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertThat(items).extracting(item -> item.get("policy_id")).containsExactly("high", "low");
        assertThat(items.get(1).get("swarmflow")).isNull();
        assertThat(items.get(1).get("source")).isEqualTo("manual");
        assertThat(out.get("total")).isEqualTo(2);
    }
}
