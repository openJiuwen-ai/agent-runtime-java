/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link ClusterSync} (port of manager_server/core/quota/cluster_sync.py). Ports the quota replay checks
 * of tests/unit_tests/manager/test_cluster_role_import_export.py
 * ({@code test_quota_replay_continues_across_pages_after_rejected_policy} and the replay part of
 * {@code test_cluster_snapshot_restores_missing_settings_policies_and_new_organization}) on a temporary SQLite
 * database; the Gateway transport is a Mockito fake.
 *
 * @since 2026-12-18
 */
class ClusterSyncTest {
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 3, 17, 10, 5, 0, 0, ZoneOffset.UTC);

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private Client client;

    private final List<Map<String, Object>> requests = new ArrayList<>();

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("quota.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition def : QuotaModels.QUOTA_TABLE_DEFINITIONS) {
            handler.initTable(def);
        }
        client = mock(Client.class);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private Map<String, Object> audit(String clusterId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", clusterId);
        row.put("created_at", NOW);
        row.put("updated_at", NOW);
        return row;
    }

    @SuppressWarnings("unchecked")
    private void recordGatewayCalls(String rejectedPolicyId) {
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
            Map<String, Object> body = (Map<String, Object>) inv.getArgument(3);
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("cluster", inv.getArgument(0));
            call.put("method", inv.getArgument(1));
            call.put("path", inv.getArgument(2));
            call.put("body", body);
            requests.add(call);
            if (rejectedPolicyId != null && rejectedPolicyId.equals(body.get("policy_id"))) {
                throw new IllegalArgumentException("Gateway rejected policy");
            }
            return Map.of("success_flag", true);
        });
    }

    @Test
    void syncQuotaPoliciesToGateway_rejectedPolicyOnSecondPage_continuesAndReportsFailure() {
        // Given: 501 workspace policies (two pages of 500) and one team policy; the Gateway rejects ws-500
        for (int i = 0; i < 501; i++) {
            Map<String, Object> row = audit("quota-replay");
            row.put("policy_id", "ws-" + i);
            row.put("policy_name", "Workspace " + i);
            row.put("limit_bytes", 1024L);
            handler.create(QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF.tableName(), row);
        }
        Map<String, Object> team = audit("quota-replay");
        team.put("policy_id", "team-next");
        handler.create(QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF.tableName(), team);
        recordGatewayCalls("ws-500");

        // When: the policies are replayed
        Map<String, QuotaPolicySyncResult> result =
                new ClusterSync(client).syncQuotaPoliciesToGateway(handler, "quota-replay");

        // Then: rows are replayed by id descending across pages, the rejection does not stop the replay
        List<Object> attempted = new ArrayList<>();
        for (Map<String, Object> call : requests) {
            attempted.add(((Map<?, ?>) call.get("body")).get("policy_id"));
        }
        List<Object> expectedWorkspace = new ArrayList<>();
        for (int i = 500; i >= 0; i--) {
            expectedWorkspace.add("ws-" + i);
        }
        assertThat(attempted.subList(0, attempted.size() - 1)).isEqualTo(expectedWorkspace);
        assertThat(attempted.get(attempted.size() - 1)).isEqualTo("team-next");
        assertThat(result.get("workspace_quota_policy"))
                .isEqualTo(new QuotaPolicySyncResult(500, List.of("ws-500")));
        assertThat(result.get("team_quota_policy")).isEqualTo(new QuotaPolicySyncResult(1, List.of()));
        assertThat(result.get("team_swarmflow_policy")).isEqualTo(new QuotaPolicySyncResult(0, List.of()));
        assertThat(result.keySet())
                .containsExactly("workspace_quota_policy", "team_quota_policy", "team_swarmflow_policy");
    }

    @Test
    void syncQuotaPoliciesToGateway_storedPolicies_putsEachTableToItsGatewayPath() {
        // Given: one policy per table, the workspace limit is the largest JS-safe integer
        long limit = 9_007_199_254_740_991L;
        Map<String, Object> ws = audit("snapshot");
        ws.put("policy_id", "ws");
        ws.put("policy_name", "Workspace");
        ws.put("match_expr", List.of());
        ws.put("limit_bytes", limit);
        handler.create("workspace_quota_policy", ws);
        Map<String, Object> team = audit("snapshot");
        team.put("policy_id", "team");
        team.put("policy_name", "Team");
        team.put("match_expr", List.of());
        team.put("max_teams_per_org", 7);
        handler.create("team_quota_policy", team);
        Map<String, Object> flow = audit("snapshot");
        flow.put("policy_id", "flow");
        flow.put("policy_name", "Swarmflow");
        flow.put("match_expr", List.of());
        handler.create("team_swarmflow_policy", flow);
        Map<String, Object> otherCluster = audit("other");
        otherCluster.put("policy_id", "elsewhere");
        otherCluster.put("limit_bytes", 1L);
        handler.create("workspace_quota_policy", otherCluster);
        recordGatewayCalls(null);

        // When
        Map<String, QuotaPolicySyncResult> result =
                new ClusterSync(client).syncQuotaPoliciesToGateway(handler, "snapshot");

        // Then: only this cluster's policies are PUT to the matching Gateway collection
        List<List<Object>> calls = new ArrayList<>();
        for (Map<String, Object> call : requests) {
            calls.add(List.of(call.get("cluster"), call.get("method"), call.get("path"),
                    ((Map<?, ?>) call.get("body")).get("policy_id")));
        }
        assertThat(calls).containsExactlyInAnyOrder(
                List.of("snapshot", "PUT", "/api/v1/workspace-quota/policies", "ws"),
                List.of("snapshot", "PUT", "/api/v1/team-quota/policies", "team"),
                List.of("snapshot", "PUT", "/api/v1/team-swarmflow/policies", "flow"));
        Map<?, ?> wsBody = (Map<?, ?>) requests.get(0).get("body");
        assertThat(((Number) wsBody.get("limit_bytes")).longValue()).isEqualTo(limit);
        assertThat(wsBody.containsKey("cluster_id")).isFalse();
        Map<?, ?> teamBody = (Map<?, ?>) requests.get(1).get("body");
        assertThat(((Number) teamBody.get("max_teams_per_org")).longValue()).isEqualTo(7L);
        assertThat(((Number) teamBody.get("max_teams_per_user")).longValue()).isEqualTo(5L);
        assertThat(result.get("workspace_quota_policy")).isEqualTo(new QuotaPolicySyncResult(1, List.of()));
    }

    @Test
    void syncQuotaPoliciesToGateway_unexpectedGatewayError_propagates() {
        // Given: a Gateway failure that is not a key/type/value error (Python lets it escape the replay)
        Map<String, Object> ws = audit("boom");
        ws.put("policy_id", "ws");
        ws.put("limit_bytes", 1L);
        handler.create("workspace_quota_policy", ws);
        when(client.gatewayRequest(eq("boom"), anyString(), anyString(), any()))
                .thenThrow(new UnsupportedOperationException("transport bug"));

        // When / Then
        assertThatThrownBy(() -> new ClusterSync(client).syncQuotaPoliciesToGateway(handler, "boom"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
