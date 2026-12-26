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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Tests for {@link TeamQuotaPolicyService} and {@link TeamQuotaPolicy} (port of
 * manager_server/core/quota/team_quota_policy.py). The Python test file
 * tests/unit_tests/manager/test_team_quota_policy.py is empty, so these tests pin the Python source behaviour:
 * bounds, "push to the Gateway first", the ownership check order, delete errors and the usage passthrough.
 *
 * @since 2026-12-18
 */
class TeamQuotaPolicyServiceTest {
    private static final String TABLE = "team_quota_policy";

    private DbHandler handler;

    private Client client;

    private TeamQuotaPolicyService svc;

    private final List<String> order = new ArrayList<>();

    @BeforeEach
    void setUp() {
        handler = mock(DbHandler.class);
        client = mock(Client.class);
        svc = new TeamQuotaPolicyService(handler, client);
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.empty());
    }

    private Map<String, Object> upsert(String policyId, long perUser, long perTeam, long perOrg) {
        return svc.upsert("cluster_01", policyId, "  ", "  ", null, 3, perUser, perTeam, perOrg, true, "u_admin");
    }

    private void gatewayOk() {
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
            order.add("gateway");
            return Map.of("success_flag", true);
        });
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
        Map<String, Object> result = upsert(null, 2, 3, 0);

        // Then
        assertThat(order).containsExactly("gateway", "create");
        assertThat(result.get("policy_name")).isEqualTo("team-quota");
        assertThat(result.get("policy_desc")).isNull();
        assertThat(result.get("match_expr")).isEqualTo(List.of());
        assertThat(result.get("max_teams_per_user")).isEqualTo(2L);
        assertThat(result.get("max_teammates_per_team")).isEqualTo(3L);
        assertThat(result.get("max_teams_per_org")).isEqualTo(0L);
        assertThat(result.get("source")).isEqualTo("manual");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(client).gatewayRequest(eq("cluster_01"), eq("PUT"), eq("/api/v1/team-quota/policies"), body.capture());
        assertThat(body.getValue().keySet()).containsExactly("policy_id", "policy_name", "policy_desc", "match_expr",
                "priority", "max_teams_per_user", "max_teammates_per_team", "max_teams_per_org", "source",
                "enabled");
        assertThat(body.getValue().get("policy_id")).isEqualTo(result.get("policy_id"));
    }

    @Test
    void upsert_limitsOutOfRange_areRejectedBeforeGateway() {
        assertThatThrownBy(() -> upsert(null, 0, 5, 0)).hasMessage("quota limits must be between 1 and 1000");
        assertThatThrownBy(() -> upsert(null, 5, 1001, 0)).hasMessage("quota limits must be between 1 and 1000");
        assertThatThrownBy(() -> upsert(null, 5, 5, -1)).hasMessage("max_teams_per_org must be between 0 and 1000");
        assertThatThrownBy(() -> svc.upsert(" ", null, null, null, null, 0, 5, 5, 0, true, null))
                .hasMessage("cluster_id is required");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
    }

    @Test
    void upsert_otherClusterPolicy_isRejectedAfterGatewayPush() {
        // Given: Python pushes to the Gateway before it checks the owner cluster of an existing policy
        when(handler.get(eq(TABLE), anyMap()))
                .thenReturn(Optional.of(Map.of("cluster_id", "cluster_other", "policy_id", "p1")));
        gatewayOk();

        // When / Then
        assertThatThrownBy(() -> upsert("p1", 5, 5, 0)).hasMessage("policy does not belong to this cluster");
        assertThat(order).containsExactly("gateway");
        verify(handler, never()).update(anyString(), anyMap(), anyMap());
    }

    @Test
    void upsert_existingPolicyUpdateReturnsNothing_fallsBackToMergedRow() {
        // Given
        Map<String, Object> stored = new HashMap<>();
        stored.put("cluster_id", "cluster_01");
        stored.put("policy_id", "p1");
        stored.put("created_by", "creator");
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(stored));
        when(handler.update(eq(TABLE), anyMap(), anyMap())).thenReturn(Optional.empty());
        gatewayOk();

        // When
        Map<String, Object> result = upsert("p1", 7, 8, 9);

        // Then
        assertThat(result.get("policy_id")).isEqualTo("p1");
        assertThat(result.get("max_teams_per_org")).isEqualTo(9L);
    }

    @Test
    void upsert_gatewayFails_wrapsAsValueError() {
        // Given
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("instance not found: 'cluster_01'"));

        // When / Then
        assertThatThrownBy(() -> upsert(null, 5, 5, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("failed to sync to gateway: instance not found: 'cluster_01'");
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void delete_missingOrOtherCluster_raisesPolicyNotFound() {
        // Given
        when(handler.get(TABLE, Map.of("policy_id", "p1")))
                .thenReturn(Optional.of(Map.of("cluster_id", "cluster_other", "policy_id", "p1")));

        // When / Then
        assertThatThrownBy(() -> svc.delete("missing", "cluster_01")).hasMessage("policy not found");
        assertThatThrownBy(() -> svc.delete("p1", "cluster_01")).hasMessage("policy not found");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
    }

    @Test
    void delete_existingPolicy_pushesGatewayBeforeManagerDelete() {
        // Given
        when(handler.get(eq(TABLE), anyMap()))
                .thenReturn(Optional.of(Map.of("cluster_id", "cluster_01", "policy_id", "p1")));
        when(handler.delete(eq(TABLE), anyMap())).thenAnswer(inv -> order.add("delete"));
        gatewayOk();

        // When
        svc.delete(" p1 ", " cluster_01 ");

        // Then
        assertThat(order).containsExactly("gateway", "delete");
        verify(client).gatewayRequest("cluster_01", "DELETE", "/api/v1/team-quota/policies/p1", Map.of());
    }

    @Test
    void listUsage_gatewayResult_passesThroughOrDefaults() {
        // Given
        Map<String, Object> inner = Map.of("items", List.of(Map.of("org_id", "o")), "count", 1);
        when(client.gatewayRequest(eq("c1"), eq("GET"), eq("/api/v1/team-quota/usage"), isNull()))
                .thenReturn(Map.of("success_flag", true, "result", inner))
                .thenReturn(Map.of("success_flag", true, "result", Map.of("other", 1)));

        // When
        Map<String, Object> first = svc.listUsage(" c1 ");
        Map<String, Object> second = svc.listUsage("c1");

        // Then
        assertThat(first).isEqualTo(inner);
        assertThat(second).isEqualTo(Map.of("items", List.of(), "count", 0));
    }

    @Test
    void listUsage_gatewayFails_wrapsAsValueError() {
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("down"));
        assertThatThrownBy(() -> svc.listUsage("c1")).hasMessage("failed to read gateway usage: down");
    }

    @Test
    void policyDict_falsyStoredValues_fallBackToDefaults() {
        // Given: Python "int(x or default)" maps stored 0 / None to the default
        Map<String, Object> row = new HashMap<>();
        row.put("policy_id", "p");
        row.put("max_teams_per_user", 0);
        row.put("max_teammates_per_team", null);
        row.put("enabled", 0);
        row.put("source", "");

        // When
        Map<String, Object> out = TeamQuotaPolicy.policyDict(row);

        // Then
        assertThat(out.get("max_teams_per_user")).isEqualTo(5L);
        assertThat(out.get("max_teammates_per_team")).isEqualTo(5L);
        assertThat(out.get("max_teams_per_org")).isEqualTo(0L);
        assertThat(out.get("priority")).isEqualTo(0L);
        assertThat(out.get("enabled")).isEqualTo(false);
        assertThat(out.get("source")).isEqualTo("manual");
    }
}
