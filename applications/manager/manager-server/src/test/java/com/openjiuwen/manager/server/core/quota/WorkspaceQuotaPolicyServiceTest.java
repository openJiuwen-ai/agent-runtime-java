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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.CommonSchemas;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyListQuery;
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
 * Tests for {@link WorkspaceQuotaPolicyService} (port of the service tests of
 * tests/unit_tests/manager/test_workspace_quota_policy.py): routing, write validation, and "push to the Gateway
 * first, then write the Manager table". The DB handler and the Gateway client are Mockito fakes, like the Python
 * {@code AsyncMock} handler and the patched {@code gateway_request}.
 *
 * @since 2026-12-18
 */
class WorkspaceQuotaPolicyServiceTest {
    private static final String TABLE = "workspace_quota_policy";

    private DbHandler handler;

    private Client client;

    private WorkspaceQuotaPolicyService svc;

    private final List<String> order = new ArrayList<>();

    @BeforeEach
    void setUp() {
        handler = mock(DbHandler.class);
        client = mock(Client.class);
        svc = new WorkspaceQuotaPolicyService(handler, client);
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(List.of());
    }

    private void gatewayRecordsOrder() {
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
            order.add("gateway");
            return Map.of("success_flag", true);
        });
    }

    private void createEchoesRow() {
        when(handler.create(eq(TABLE), anyMap())).thenAnswer(inv -> {
            order.add("create");
            return new LinkedHashMap<String, Object>(inv.getArgument(1));
        });
    }

    private Map<String, Object> create(String name, String desc, Object expr, int priority, long limit,
            String sourceOrderNum) {
        return svc.create("cluster_01", name, desc, expr, priority, limit, 80, 100, sourceOrderNum, null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lastGatewayBody() {
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(client).gatewayRequest(anyString(), anyString(), anyString(), body.capture());
        return body.getValue();
    }

    @Test
    void create_validPolicy_pushesGatewayBeforeManagerWrite() {
        // Given
        gatewayRecordsOrder();
        createEchoesRow();

        // When
        Map<String, Object> result = create("\u4e2a\u4eba\u989d\u5ea6", "\u6d4b\u8bd5\u63cf\u8ff0",
                "user_id == 'u_123'", 10, 21_474_836_480L, null);

        // Then
        assertThat(order).containsExactly("gateway", "create");
        assertThat(result.get("cluster_id")).isEqualTo("cluster_01");
        assertThat(result.get("policy_name")).isEqualTo("\u4e2a\u4eba\u989d\u5ea6");
        assertThat(result.get("policy_desc")).isEqualTo("\u6d4b\u8bd5\u63cf\u8ff0");
        assertThat(result.get("priority")).isEqualTo(10);
        assertThat(result.get("soft_percent")).isEqualTo(80);
        assertThat(result.get("hard_percent")).isEqualTo(100);
        assertThat(result.get("limit_bytes")).isEqualTo(21_474_836_480L);
        assertThat(result.get("source")).isEqualTo("manual");
        assertThat(result.get("locked")).isEqualTo(false);
        ArgumentCaptor<String> cluster = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> method = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(client).gatewayRequest(cluster.capture(), method.capture(), path.capture(), body.capture());
        assertThat(cluster.getValue()).isEqualTo("cluster_01");
        assertThat(method.getValue()).isEqualTo("PUT");
        assertThat(path.getValue()).isEqualTo("/api/v1/workspace-quota/policies");
        assertThat(body.getValue()).doesNotContainKey("cluster_id");
        assertThat(body.getValue().get("policy_id")).isEqualTo(result.get("policy_id"));
        assertThat(body.getValue().get("policy_name")).isEqualTo("\u4e2a\u4eba\u989d\u5ea6");
        assertThat(body.getValue().get("source")).isEqualTo("manual");
        assertThat(body.getValue().get("policy_desc")).isEqualTo("\u6d4b\u8bd5\u63cf\u8ff0");
    }

    @Test
    void create_zeroAndUnlimitedLimit_areAccepted() {
        // Given
        gatewayRecordsOrder();
        createEchoesRow();

        // When
        Map<String, Object> zero = create("\u96f6\u914d\u989d", null, List.of(), 20, 0L, null);
        Map<String, Object> unlimited = create("\u65e0\u9650\u5236", null, "user_id == 'u1'", 10, -1L, null);

        // Then
        assertThat(zero.get("limit_bytes")).isEqualTo(0L);
        assertThat(unlimited.get("limit_bytes")).isEqualTo(-1L);
    }

    @Test
    void create_negativeLimitOtherThanUnlimited_isRejected() {
        // When / Then
        assertThatThrownBy(() -> create("\u975e\u6cd5", null, List.of(), 100, -2L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("limit_bytes must be -1 or between 0 and " + CommonSchemas.QUOTA_MAX_BYTES);
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void create_limitAboveSafeMax_isRejected() {
        // When / Then
        assertThatThrownBy(() -> create("\u8d85\u9650", null, List.of(), 100,
                CommonSchemas.QUOTA_MAX_BYTES + 1, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit_bytes");
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void create_gatewayFails_doesNotWriteManager() {
        // Given
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("down"));

        // When / Then
        assertThatThrownBy(() -> create("\u5e73\u53f0\u9ed8\u8ba4", null, List.of(), 100, 1L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("failed to sync to gateway: down");
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void create_duplicatePriority_isRejectedBeforeGateway() {
        // Given: an enabled policy already uses priority 10
        Map<String, Object> other = new HashMap<>();
        other.put("policy_id", "other");
        other.put("priority", 10);
        other.put("match_expr", "group_id == 'g_other'");
        other.put("enabled", true);
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(List.of(other));

        // When / Then
        assertThatThrownBy(() -> create("\u4e2a\u4eba\u989d\u5ea6", null, "user_id == 'u_123'", 10, 1L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("priority already used by an enabled policy in this cluster");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void create_negativePriority_isRejectedForAdmin() {
        assertThatThrownBy(() -> create("\u975e\u6cd5\u8d1f\u4f18\u5148\u7ea7", null, "user_id == 'u1'", -1,
                1024L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("priority < 0");
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void create_adminSetsSourceOrderNum_isRejected() {
        assertThatThrownBy(() -> create("\u4f2a\u9020\u5ba1\u6279", null, "user_id == 'u1'", 10, 1024L,
                "apr_fake"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("source_order_num can only be set by the approval flow");
        verify(handler, never()).create(anyString(), anyMap());
    }

    @Test
    void delete_existingPolicy_pushesGatewayBeforeManagerDelete() {
        // Given
        Map<String, Object> row = new HashMap<>();
        row.put("policy_id", "qp_01");
        row.put("cluster_id", "cluster_01");
        row.put("match_expr", "user_id == 'u_123'");
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));
        when(handler.delete(eq(TABLE), anyMap())).thenAnswer(inv -> order.add("delete"));
        gatewayRecordsOrder();

        // When
        svc.delete("qp_01", null);

        // Then
        assertThat(order).containsExactly("gateway", "delete");
        ArgumentCaptor<String> method = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        verify(client).gatewayRequest(eq("cluster_01"), method.capture(), path.capture(), any());
        assertThat(method.getValue()).isEqualTo("DELETE");
        assertThat(path.getValue()).isEqualTo("/api/v1/workspace-quota/policies/qp_01");
    }

    @Test
    void delete_fullMatchPolicy_isAllowed() {
        // Given
        Map<String, Object> row = new HashMap<>();
        row.put("policy_id", "qp_default");
        row.put("cluster_id", "cluster_01");
        row.put("match_expr", List.of());
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));
        when(handler.delete(eq(TABLE), anyMap())).thenAnswer(inv -> order.add("delete"));
        gatewayRecordsOrder();

        // When
        svc.delete("qp_default", null);

        // Then
        assertThat(order).containsExactly("gateway", "delete");
        verify(client).gatewayRequest("cluster_01", "DELETE", "/api/v1/workspace-quota/policies/qp_default",
                Map.of());
    }

    @Test
    void delete_otherClusterOrMissing_raisesNotFound() {
        // Given
        Map<String, Object> row = new HashMap<>();
        row.put("policy_id", "qp_01");
        row.put("cluster_id", "cluster_01");
        when(handler.get(eq(TABLE), eq(Map.of("policy_id", "qp_01")))).thenReturn(Optional.of(row));
        when(handler.get(eq(TABLE), eq(Map.of("policy_id", "missing")))).thenReturn(Optional.empty());

        // When / Then
        assertThatThrownBy(() -> svc.delete("qp_01", "cluster_02"))
                .hasMessage("workspace quota policy not found");
        assertThatThrownBy(() -> svc.delete("missing", null))
                .hasMessage("workspace quota policy not found");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
    }

    private static Map<String, Object> quotaRow(String policyId, int priority, Object matchExpr, long limitBytes,
            boolean enabled, String source, String sourceOrderNum, String policyName, String policyDesc) {
        Map<String, Object> row = new HashMap<>();
        row.put("policy_id", policyId);
        row.put("cluster_id", "cluster_01");
        row.put("policy_name", policyName != null ? policyName : policyId);
        row.put("policy_desc", policyDesc);
        row.put("match_expr", matchExpr);
        row.put("priority", priority);
        row.put("limit_bytes", limitBytes);
        row.put("soft_percent", 80);
        row.put("hard_percent", 100);
        row.put("source", source);
        row.put("source_order_num", sourceOrderNum);
        row.put("enabled", enabled);
        row.put("created_at", null);
        row.put("updated_at", null);
        return row;
    }

    private static WorkspaceQuotaPolicyListQuery query(Boolean enabled, String search, String sortBy,
            String sortOrder, Integer page, Integer pageSize) {
        return new WorkspaceQuotaPolicyListQuery(null, enabled, search, sortBy, sortOrder, page, pageSize);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> ids(Map<String, Object> data) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) data.get("items")) {
            out.add(item.get("policy_id"));
        }
        return out;
    }

    @Test
    void listPolicies_filtersSortsAndPagesOnServer() {
        // Given
        long gib = 1024L * 1024L * 1024L;
        List<Map<String, Object>> rows = List.of(
                quotaRow("wide", 100, List.of(), 1L, false, "manual", null, "\u5e73\u53f0\u9ed8\u8ba4", null),
                quotaRow("org", 50, "group_id == 'g_sales'", 5 * gib, true, "approval", "ORD-9",
                        "\u9500\u552e\u7ec4\u7ec4\u7ec7\u989d\u5ea6", "\u7ec4\u7ec7\u7ea7"),
                quotaRow("person", 10, "user_id == 'u_123'", 20 * gib, true, "manual", null,
                        "\u4e2a\u4eba\u989d\u5ea6", null));
        List<Map<String, Object>> seenFilters = new ArrayList<>();
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenAnswer(inv -> {
            Map<String, Object> filters = inv.getArgument(1);
            seenFilters.add(filters);
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (filters != null && filters.containsKey("enabled")
                        && !row.get("enabled").equals(filters.get("enabled"))) {
                    continue;
                }
                matched.add(row);
            }
            return matched;
        });

        // When / Then: default order is priority ascending
        Map<String, Object> dflt = svc.listPolicies("cluster_01", query(null, null, null, null, null, null));
        assertThat(ids(dflt)).containsExactly("person", "org", "wide");
        assertThat(dflt.get("total")).isEqualTo(3);
        assertThat(dflt.get("page")).isEqualTo(1);
        assertThat(dflt.get("page_size")).isEqualTo(20);
        assertThat(seenFilters.get(0).get("cluster_id")).isEqualTo("cluster_01");
        assertThat(seenFilters.get(0)).doesNotContainKey("enabled");

        assertThat(ids(svc.listPolicies("cluster_01", query(true, null, null, null, null, null))))
                .containsExactly("person", "org");

        Map<String, Object> searched = svc.listPolicies("cluster_01",
                query(null, "\u9500\u552e\u7ec4", null, null, null, null));
        assertThat(ids(searched)).containsExactly("org");
        assertThat(searched.get("total")).isEqualTo(1);

        assertThat(ids(svc.listPolicies("cluster_01", query(null, null, "policy_name", "asc", null, null))))
                .containsExactly("person", "wide", "org");

        Map<String, Object> byLimit = svc.listPolicies("cluster_01",
                query(null, null, "limit_bytes", "desc", null, 2));
        assertThat(ids(byLimit)).containsExactly("person", "org");
        assertThat(byLimit.get("total")).isEqualTo(3);

        Map<String, Object> pageTwo = svc.listPolicies("cluster_01",
                query(null, null, "limit_bytes", "desc", 2, 2));
        assertThat(ids(pageTwo)).containsExactly("wide");
        assertThat(pageTwo.get("page")).isEqualTo(2);

        assertThat(ids(svc.listPolicies("cluster_01", query(null, null, "not_a_field", "desc", null, null))))
                .containsExactly("person", "org", "wide");
    }

    @Test
    void effective_matchingPolicy_returnsLimitsOfLowestPriority() {
        // Given
        List<Map<String, Object>> rows = List.of(
                quotaRow("wide", 100, List.of(), 1L, true, "manual", null, null, null),
                quotaRow("person", 10, "user_id == 'u_1'", 7L, true, "manual", null, null, null));
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(rows);

        // When
        Optional<Map<String, Object>> data = svc.effective(" cluster_01 ", "u_1", "g", "b");
        Optional<Map<String, Object>> none = svc.effective("", "u_1", "g", "b");

        // Then
        assertThat(data).isPresent();
        assertThat(data.get()).containsExactly(
                Map.entry("cluster_id", "cluster_01"),
                Map.entry("user_id", "u_1"),
                Map.entry("group_id", "g"),
                Map.entry("bot_id", "b"),
                Map.entry("limit_bytes", 7L),
                Map.entry("source_policy_id", "person"),
                Map.entry("soft_percent", 80),
                Map.entry("hard_percent", 100));
        assertThat(none).isEmpty();
    }

    @Test
    void assertUnique_duplicateNegativePriority_isAllowedForApprovalPolicies() {
        // Given: an approval policy at -1; a second approval-sourced row (written by the approval flow) is enabled
        Map<String, Object> existing = quotaRow("apr_a", WorkspaceQuotaPolicy.APPROVAL_POLICY_PRIORITY,
                "user_id == 'u_a' and group_id == 'g' and bot_id == 'b'", 1L, true, "approval", "apr_01", null, null);
        Map<String, Object> second = quotaRow("apr_b", WorkspaceQuotaPolicy.APPROVAL_POLICY_PRIORITY,
                "user_id == 'u_b' and group_id == 'g' and bot_id == 'b'", 1L, false, "approval", "apr_02", null,
                null);
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(List.of(existing));
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(second));
        when(handler.update(eq(TABLE), anyMap(), anyMap())).thenAnswer(inv -> {
            Map<String, Object> merged = new HashMap<>(second);
            merged.putAll(inv.getArgument(2));
            return Optional.of(merged);
        });
        gatewayRecordsOrder();

        // When: enabling it runs the uniqueness check at priority -1 against apr_a
        Optional<Map<String, Object>> updated = svc.update("apr_b", Map.of("enabled", true), null, "cluster_01");

        // Then: the shared negative priority is not a conflict
        assertThat(updated).isPresent();
        assertThat(updated.get().get("priority")).isEqualTo(-1);
        assertThat(updated.get().get("enabled")).isEqualTo(true);
    }

    @Test
    void update_approvalSourcedPolicy_onlyEnabledMayChange() {
        // Given
        Map<String, Object> row = quotaRow("qp_apr", -1, "user_id == 'u1' and group_id == 'g' and bot_id == 'b'",
                20_000L, true, "approval", "apr_01", "quota-expand-apr_01", "Created by workspace quota approval");
        row.put("created_by", "u_admin");
        row.put("updated_by", "u_admin");
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));
        when(handler.listRecords(anyString(), any(), anyInt(), anyInt())).thenReturn(List.of(row));
        Map<String, Object> disabled = new HashMap<>(row);
        disabled.put("enabled", false);
        when(handler.update(eq(TABLE), anyMap(), anyMap())).thenReturn(Optional.of(disabled));

        // When / Then: a locked field is refused before any Gateway call
        assertThatThrownBy(() -> svc.update("qp_apr", Map.of("limit_bytes", 30_000), null, "cluster_01"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("approval-sourced policy is locked; only enabled can be changed (refused: limit_bytes)");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());

        gatewayRecordsOrder();
        Optional<Map<String, Object>> updated = svc.update("qp_apr", Map.of("enabled", false), null, "cluster_01");
        assertThat(updated).isPresent();
        assertThat(updated.get().get("locked")).isEqualTo(true);
        assertThat(updated.get().get("enabled")).isEqualTo(false);
        Map<String, Object> body = lastGatewayBody();
        assertThat(body.get("source")).isEqualTo("approval");
        assertThat(body.get("source_order_num")).isEqualTo("apr_01");
        assertThat(body.get("enabled")).isEqualTo(false);
    }

    @Test
    void update_otherCluster_returnsEmpty() {
        // Given
        Map<String, Object> row = quotaRow("p", 1, "user_id == 'u'", 1L, true, "manual", null, null, null);
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));

        // When
        Optional<Map<String, Object>> updated = svc.update("p", Map.of("enabled", false), null, "cluster_02");

        // Then
        assertThat(updated).isEmpty();
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
    }

    @Test
    void update_hardNotAboveSoft_isRejected() {
        // Given
        Map<String, Object> row = quotaRow("p", 1, "user_id == 'u'", 1L, true, "manual", null, null, null);
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.of(row));

        // When / Then
        assertThatThrownBy(() -> svc.update("p", Map.of("soft_percent", 90, "hard_percent", 90), null, null))
                .hasMessage("hard_percent must be greater than soft_percent");
    }
}
