/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaUsageListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
 * Tests for {@link WorkspaceQuotaUsageService} and the module functions of {@link WorkspaceQuotaUsage} (port of
 * tests/unit_tests/manager/test_workspace_quota_usage.py): Gateway sync, write to Manager, then query.
 *
 * @since 2026-12-18
 */
class WorkspaceQuotaUsageServiceTest {
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 3, 17, 10, 5, 0, 0, ZoneOffset.UTC);

    private DbHandler handler;

    private Client client;

    private WorkspaceQuotaUsageService svc;

    @BeforeEach
    void setUp() {
        handler = mock(DbHandler.class);
        client = mock(Client.class);
        svc = new WorkspaceQuotaUsageService(handler, new WorkspaceQuotaPolicyService(handler, client), client);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.empty());
    }

    private static WorkspaceQuotaUsageListQuery query(String search) {
        return new WorkspaceQuotaUsageListQuery(null, null, null, search, null, null, null);
    }

    private static Map<String, Object> usageRow(String userId, String groupId, String botId, long used, long limit,
            String policyId) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", "cluster_01");
        row.put("user_id", userId);
        row.put("group_id", groupId);
        row.put("bot_id", botId);
        row.put("used_bytes", used);
        row.put("limit_bytes", limit);
        row.put("source_policy_id", policyId);
        row.put("status", "ok");
        row.put("reported_at", NOW);
        return row;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> data) {
        return (List<Map<String, Object>>) data.get("items");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> data) {
        return (Map<String, Object>) data.get("summary");
    }

    @Test
    void listUsage_gatewayReturnsItems_syncsAndReturnsManagerRows() {
        // Given: no enabled policies, then the stored usage row
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(
                List.of(),
                List.of(usageRow("u_123", "g_sales", "bot_writer", 5_368_709_120L, 21_474_836_480L, "qp_01")));
        when(handler.create(anyString(), anyMap())).thenReturn(Map.of("id", 1));
        Map<String, Object> gatewayItem = new LinkedHashMap<>();
        gatewayItem.put("user_id", "u_123");
        gatewayItem.put("group_id", "g_sales");
        gatewayItem.put("bot_id", "bot_writer");
        gatewayItem.put("used_bytes", 5_368_709_120L);
        gatewayItem.put("limit_bytes", 21_474_836_480L);
        gatewayItem.put("source_policy_id", "qp_01");
        gatewayItem.put("status", "ok");
        gatewayItem.put("reported_at", "2026-03-17T10:05:00Z");
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(
                Map.of("success_flag", true, "result", Map.of("items", List.of(gatewayItem))));

        // When
        Map<String, Object> data = svc.listUsage("cluster_01",
                new WorkspaceQuotaUsageListQuery(null, null, null, null, null, 1, 20), "admin");

        // Then
        assertThat(data.get("total")).isEqualTo(1);
        assertThat(items(data).get(0).get("user_id")).isEqualTo("u_123");
        assertThat(items(data).get(0).get("cluster_id")).isEqualTo("cluster_01");
        assertThat(items(data).get(0).get("reported_at")).isEqualTo("2026-03-17T10:05:00Z");
        assertThat(summary(data).get("subject_count")).isEqualTo(1);
        assertThat(summary(data).get("ok_count")).isEqualTo(1);
        verify(client, times(1)).gatewayRequest(eq("cluster_01"), eq("GET"),
                eq("/api/v1/workspace-quota/usage?limit=100"), eq(Map.of()));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> created = ArgumentCaptor.forClass(Map.class);
        verify(handler, times(1)).create(eq("workspace_quota_usage"), created.capture());
        assertThat(created.getValue().get("reported_at")).isEqualTo(NOW);
        assertThat(created.getValue().get("created_by")).isEqualTo("admin");
        assertThat(created.getValue().get("limit_bytes")).isEqualTo(21_474_836_480L);
    }

    @Test
    void listUsage_gatewayFails_fallsBackToLocalCache() {
        // Given
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(
                List.of(),
                List.of(usageRow("u_cached", "", "bot_a", 100L, 1000L, "qp_x")));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("gateway down"));

        // When
        Map<String, Object> data = svc.listUsage("cluster_01", query(null), null);

        // Then
        assertThat(data.get("total")).isEqualTo(1);
        assertThat(items(data).get(0).get("user_id")).isEqualTo("u_cached");
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void listUsage_gatewayOmitsPolicyFields_synthesizesStatusFromEffectivePolicy() {
        // Given
        Map<String, Object> policy = new HashMap<>();
        policy.put("policy_id", "qp_01");
        policy.put("priority", 10);
        policy.put("enabled", true);
        policy.put("match_expr", List.of());
        policy.put("limit_bytes", 1000L);
        policy.put("soft_percent", 80);
        policy.put("hard_percent", 100);
        Map<String, Object> stored = new HashMap<>();
        when(handler.create(anyString(), anyMap())).thenAnswer(inv -> {
            stored.putAll(inv.getArgument(1));
            return inv.getArgument(1);
        });
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenAnswer(inv -> {
            String table = inv.getArgument(0);
            int offset = inv.getArgument(3);
            if ("workspace_quota_policy".equals(table)) {
                return offset == 0 ? List.of(policy) : List.of();
            }
            return offset == 0 && !stored.isEmpty() ? List.of(new HashMap<>(stored)) : List.of();
        });
        Map<String, Object> gatewayItem = Map.of("user_id", "u_1", "group_id", "g_1", "bot_id", "b_1",
                "used_bytes", 900, "reported_at", "2026-03-17T10:05:00Z");
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(
                Map.of("success_flag", true, "result", Map.of("items", List.of(gatewayItem))));

        // When
        Map<String, Object> data = svc.listUsage("cluster_01", query(null), null);

        // Then
        assertThat(stored.get("status")).isEqualTo("warn");
        assertThat(stored.get("limit_bytes")).isEqualTo(1000L);
        assertThat(stored.get("source_policy_id")).isEqualTo("qp_01");
        assertThat(summary(data).get("warn_count")).isEqualTo(1);
    }

    @Test
    void listUsage_search_matchesUserGroupOrBot() {
        // Given
        List<Map<String, Object>> rows = List.of(
                usageRow("alice", "g_sales", "bot_a", 100L, 1000L, "qp_1"),
                usageRow("bob", "g_eng", "bot_writer", 200L, 1000L, "qp_1"));
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenAnswer(inv -> {
            String table = inv.getArgument(0);
            int offset = inv.getArgument(3);
            if ("workspace_quota_policy".equals(table) || offset != 0) {
                return List.of();
            }
            return new ArrayList<>(rows);
        });
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("skip sync"));

        // When
        Map<String, Object> byUser = svc.listUsage("cluster_01", query("ali"), null);
        Map<String, Object> byGroup = svc.listUsage("cluster_01", query("eng"), null);
        Map<String, Object> byBot = svc.listUsage("cluster_01", query("writer"), null);

        // Then
        assertThat(items(byUser)).extracting(item -> item.get("user_id")).containsExactly("alice");
        assertThat(items(byGroup)).extracting(item -> item.get("user_id")).containsExactly("bob");
        assertThat(items(byBot)).extracting(item -> item.get("user_id")).containsExactly("bob");
        assertThat(summary(byBot).get("subject_count")).isEqualTo(1);
    }

    @Test
    void listUsage_invalidStatusOrBlankCluster_raisesValueError() {
        assertThatThrownBy(() -> svc.listUsage("cluster_01",
                new WorkspaceQuotaUsageListQuery(null, null, null, null, "bad", null, null), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("status must be ok, warn, or block");
        assertThatThrownBy(() -> svc.listUsage(" ", query(null), null))
                .hasMessage("cluster_id is required");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
    }

    @Test
    void listUsage_filters_areForwardedToGatewayQueryString() {
        // Given
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(List.of());
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(Map.of());

        // When
        svc.listUsage("cluster_01",
                new WorkspaceQuotaUsageListQuery(" u 1 ", "", " b&1 ", null, " WARN ", null, null), null);

        // Then: user/bot are stripped, an empty group is still sent, values are quote_plus encoded
        verify(client).gatewayRequest("cluster_01", "GET",
                "/api/v1/workspace-quota/usage?limit=100&user_id=u+1&group_id=&bot_id=b%261", Map.of());
    }

    @Test
    void usageStatus_thresholds_followDesignRules() {
        assertThat(WorkspaceQuotaUsage.usageStatus(10, -1, 80, 100)).isEqualTo("ok");
        assertThat(WorkspaceQuotaUsage.usageStatus(0, 0, 80, 100)).isEqualTo("ok");
        assertThat(WorkspaceQuotaUsage.usageStatus(1, 0, 80, 100)).isEqualTo("block");
        assertThat(WorkspaceQuotaUsage.usageStatus(79, 100, 80, 100)).isEqualTo("ok");
        assertThat(WorkspaceQuotaUsage.usageStatus(80, 100, 80, 100)).isEqualTo("warn");
        assertThat(WorkspaceQuotaUsage.usageStatus(100, 100, 80, 100)).isEqualTo("block");
    }

    @Test
    void buildSummary_rows_countsStatusesAndKeepsTopTenByUsage() {
        // Given
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Map<String, Object> item = WorkspaceQuotaUsage.usageDict(usageRow("u" + i, "g", "b", i, 100L, "p"));
            item.put("status", i % 3 == 0 ? "warn" : i % 3 == 1 ? "block" : "ok");
            rows.add(item);
        }

        // When
        Map<String, Object> out = WorkspaceQuotaUsage.buildSummary(rows);

        // Then
        assertThat(out.get("subject_count")).isEqualTo(12);
        assertThat(out.get("total_used_bytes")).isEqualTo(66L);
        assertThat(out.get("warn_count")).isEqualTo(4);
        assertThat(out.get("block_count")).isEqualTo(4);
        assertThat(out.get("ok_count")).isEqualTo(4);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top = (List<Map<String, Object>>) out.get("top_items");
        assertThat(top).hasSize(10);
        assertThat(top.get(0).get("user_id")).isEqualTo("u11");
        assertThat(top.get(0).keySet())
                .containsExactly("user_id", "group_id", "bot_id", "used_bytes", "limit_bytes", "status");
    }

    @Test
    void listUsage_equalUsageNonBmpUserIds_sortedByCodePointLikePython() {
        // Given equal used_bytes and user ids that UTF-16 order sorts the other way round
        List<Map<String, Object>> rows = List.of(
                usageRow("u_\uD83D\uDE00", "g", "b", 100L, 1000L, "qp_1"),
                usageRow("u_\uFF01", "g", "b", 100L, 1000L, "qp_1"),
                usageRow("u_z", "g", "b", 500L, 1000L, "qp_1"));
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenAnswer(inv -> {
            String table = inv.getArgument(0);
            int offset = inv.getArgument(3);
            if ("workspace_quota_policy".equals(table) || offset != 0) {
                return List.of();
            }
            return new ArrayList<>(rows);
        });
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("skip sync"));

        // When
        Map<String, Object> data = svc.listUsage("cluster_01", query(null), null);

        // Then: (-used_bytes, user_id, ...) with Python str order ('\uff01' < '\U0001F600')
        assertThat(items(data)).extracting(item -> item.get("user_id"))
                .containsExactly("u_z", "u_\uFF01", "u_\uD83D\uDE00");
    }
}
