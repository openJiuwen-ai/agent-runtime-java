/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.approval;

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

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicyService;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.ApprovalModels;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_approval.py (workspace quota expansion approval: submission uniqueness,
 * state machine and post-approval sync), plus SQLite-backed checks of the transactional submission and expiry
 * paths that the Python tests cover with SQLAlchemy mocks.
 *
 * <p>{@code test_http_submit_and_mine_routes} exercises user_console_routers and is not ported here.
 *
 * @since 2026-12-18
 */
class ApprovalServiceTest {
    private static final String ORDER_TABLE = ApprovalModels.APPROVAL_ORDER_TABLE_DEF.tableName();
    private static final String RECORD_TABLE = ApprovalModels.APPROVAL_RECORD_TABLE_DEF.tableName();
    private static final String POLICY_TABLE = QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF.tableName();
    private static final Instant NOW_INSTANT = Instant.parse("2026-03-17T10:00:00Z");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 3, 17, 10, 0);
    private static final String REASON = "\u9879\u76ee\u4ea4\u4ed8\u4ea7\u51fa\u8f83\u591a";

    private static Map<String, Object> applyData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workspace_key", "workspace_abc");
        data.put("current_limit_bytes", 5_000);
        data.put("requested_limit_bytes", 20_000);
        data.put("used_bytes", 4_000);
        data.put("usage_percent", 80.0);
        data.put("source_policy_id", "qp_default");
        return data;
    }

    private static Map<String, Object> orderRow(Object... overrides) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("order_num", "apr_01");
        row.put("business_type", Service.WORKSPACE_QUOTA_EXPAND);
        row.put("title", "Workspace expansion");
        row.put("status", "pending");
        row.put("applicant_id", "u_app");
        row.put("approver_id", null);
        row.put("group_id", "g_sales");
        row.put("bot_id", "bot_writer");
        row.put("cluster_id", "cluster_01");
        row.put("reason", REASON);
        row.put("apply_data", applyData());
        row.put("result_data", null);
        row.put("finished_at", null);
        row.put("created_at", NOW);
        row.put("updated_at", NOW);
        for (int i = 0; i < overrides.length; i += 2) {
            row.put((String) overrides[i], overrides[i + 1]);
        }
        return row;
    }

    /** Builds the service with an injected approver list and display names (Python patches). */
    private static ApprovalService service(DbHandler handler, List<String> approvers, Map<String, String> names,
            Client client, WorkspaceQuotaPolicyService quota) {
        AuthzService authz = mock(AuthzService.class);
        when(authz.listUsersWithPermission("approval:act")).thenReturn(approvers);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("authz", authz);
        beans.addBean("clock", Clock.fixed(NOW_INSTANT, ZoneOffset.UTC));
        if (quota != null) {
            beans.addBean("quota", quota);
        }
        return new ApprovalService(handler, beans.getBeanProvider(AuthzService.class),
                beans.getBeanProvider(WorkspaceQuotaPolicyService.class), client, new MockEnvironment(),
                beans.getBeanProvider(Clock.class)) {
            @Override
            protected Map<String, String> lookupDisplayNames(List<String> userIds) {
                return names;
            }
        };
    }

    private static ApprovalService service(DbHandler handler) {
        return service(handler, List.of(), Map.of(), mock(Client.class), null);
    }

    private static List<Object> orderNums(List<Map<String, Object>> items) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> item : items) {
            out.add(item.get("order_num"));
        }
        return out;
    }

    // ------------------------------------------------------------------ ports of test_approval.py

    @Test
    void submitWorkspaceQuotaExpand_nonIncreasingQuota_throwsValueError() {
        // Given
        ApprovalService svc = service(mock(DbHandler.class));

        // When / Then
        assertThatThrownBy(() -> svc.submitWorkspaceQuotaExpand("u_app", "g_sales", "bot_writer", "cluster_01",
                "wk", 5000, 5000, 1000, "qp_01", "\u6301\u5e73", "u_admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requested_limit_bytes");
    }

    @Test
    void act_applicantApprovesOwnRequest_throwsPermissionError() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(ORDER_TABLE), anyMap())).thenReturn(Optional.of(orderRow()));
        ApprovalService svc = service(handler);

        // When / Then
        assertThatThrownBy(() -> svc.act("apr_01", "u_app", "approve", null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("applicant cannot");
    }

    @Test
    void act_nonDesignatedApprover_throwsPermissionError() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(ORDER_TABLE), anyMap())).thenReturn(Optional.of(orderRow("approver_id", "u_admin")));
        ApprovalService svc = service(handler);

        // When / Then
        assertThatThrownBy(() -> svc.act("apr_01", "u_other", "approve", null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("designated approver");
    }

    @Test
    void listMine_designatedApprover_showsDesignatedApproverOnly() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt()))
                .thenReturn(List.of(orderRow("approver_id", "u_admin")));
        ApprovalService svc = service(handler, List.of("u_admin", "u_mgr"),
                Map.of("u_admin", "\u5e73\u53f0\u7ba1\u7406\u5458", "u_mgr", "\u7ecf\u7406"), mock(Client.class), null);

        // When
        List<Map<String, Object>> items = svc.listMine("u_app");

        // Then
        assertThat(items.get(0)).containsEntry("approver_id", "u_admin");
        assertThat(items.get(0).get("current_approvers"))
                .isEqualTo(List.of(Map.of("user_id", "u_admin", "display_name", "\u5e73\u53f0\u7ba1\u7406\u5458")));
    }

    @Test
    void listOrders_todoView_onlyDesignatedApprover() {
        // Given
        List<Map<String, Object>> rows = List.of(
                orderRow("order_num", "apr_mine", "applicant_id", "u_admin", "approver_id", "u_admin"),
                orderRow("order_num", "apr_other", "applicant_id", "u_app", "approver_id", "u_other"),
                orderRow("order_num", "apr_open", "applicant_id", "u_app", "approver_id", null),
                orderRow("order_num", "apr_for_me", "applicant_id", "u_app", "approver_id", "u_admin"),
                orderRow("order_num", "apr_done", "applicant_id", "u_app", "approver_id", "u_admin",
                        "status", "approved"));
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenAnswer(invocation -> {
            Map<?, ?> filters = invocation.getArgument(1);
            Object status = filters.get("status");
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (status == null || status.equals(row.get("status"))) {
                    out.add(row);
                }
            }
            return out;
        });
        ApprovalService svc = service(handler);

        // When
        List<Map<String, Object>> items = svc.listOrders("u_admin", null, "todo", null, null);
        List<Map<String, Object>> pendingOnly = svc.listOrders("u_admin", null, "todo", "pending", null);

        // Then
        assertThat(orderNums(items)).containsExactly("apr_for_me", "apr_done");
        assertThat(items.get(0)).containsEntry("reason", REASON);
        assertThat(orderNums(pendingOnly)).containsExactly("apr_for_me");
    }

    @Test
    void listOrders_todoSearch_filtersByOrderNumAndReason() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(
                orderRow("order_num", "apr_alpha", "applicant_id", "u_app", "approver_id", "u_admin",
                        "title", "Workspace expansion", "reason", "\u78c1\u76d8\u544a\u6025"),
                orderRow("order_num", "apr_beta", "applicant_id", "u_app", "approver_id", "u_admin",
                        "title", "\u53e6\u4e00\u5355", "reason", "\u9879\u76ee\u4ea4\u4ed8")));
        ApprovalService svc = service(handler);

        // When
        List<Map<String, Object>> byOrder = svc.listOrders("u_admin", null, "todo", null, null, "APR_BETA");
        List<Map<String, Object>> byReason = svc.listOrders("u_admin", null, "todo", null, null, "\u78c1\u76d8");

        // Then
        assertThat(orderNums(byOrder)).containsExactly("apr_beta");
        assertThat(orderNums(byReason)).containsExactly("apr_alpha");
    }

    @Test
    void listMine_search_matchesOrderTitleAliasesSkillNameAndReason() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(
                orderRow("order_num", "apr_01", "title", "Workspace expansion", "reason", REASON),
                // Not an expansion / skill type, so title aliases do not interfere with the order/reason search.
                orderRow("order_num", "apr_02", "business_type", "other", "title", "\u53e6\u4e00\u5355",
                        "reason", "\u78c1\u76d8\u544a\u6025", "created_at", LocalDateTime.of(2026, 3, 18, 10, 0)),
                orderRow("order_num", "apr_03", "business_type", Service.SKILL_UPLOAD,
                        "title", "Upload skill foo-skill", "reason", "\u9700\u8981\u65b0\u5de5\u5177",
                        "apply_data", Map.of("skill_name", "foo-skill", "digest", "d1"),
                        "created_at", LocalDateTime.of(2026, 3, 19, 10, 0))));
        ApprovalService svc = service(handler);

        // When / Then
        assertThat(orderNums(svc.listMine("u_app", null, null, "APR_02"))).containsExactly("apr_02");
        assertThat(orderNums(svc.listMine("u_app", null, null, "Workspace"))).containsExactly("apr_01");
        assertThat(orderNums(svc.listMine("u_app", null, null, "\u5de5\u4f5c\u533a"))).containsExactly("apr_01");
        assertThat(orderNums(svc.listMine("u_app", null, null, "\u4e0a\u4f20\u6280\u80fd")))
                .containsExactly("apr_03");
        assertThat(orderNums(svc.listMine("u_app", null, null, "foo-skill"))).containsExactly("apr_03");
        assertThat(orderNums(svc.listMine("u_app", null, null, "\u78c1\u76d8"))).containsExactly("apr_02");
        assertThat(svc.listMine("u_app", null, null, "\u4e0d\u5b58\u5728\u7684\u5173\u952e\u5b57")).isEmpty();
    }

    @Test
    void cancel_otherUserThenApplicant_onlyApplicantCancels() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(ORDER_TABLE), anyMap())).thenReturn(Optional.of(orderRow()));
        ApprovalService svc = service(handler);

        // When / Then
        assertThatThrownBy(() -> svc.cancel("apr_01", "u_other"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("only applicant");
        Optional<Map<String, Object>> cancelled = svc.cancel("apr_01", "u_app");
        assertThat(cancelled).contains(Map.of("order_num", "apr_01", "status", "cancelled"));
        verify(handler).update(eq(ORDER_TABLE), anyMap(), anyMap());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void act_gatewaySyncFails_recordsFailureAndAllowsRetry() {
        // Given: no existing personal policy, the Gateway push fails
        Map<String, Object> row = orderRow();
        Map<String, Object> policyStored = new LinkedHashMap<>();
        policyStored.put("policy_id", "qp_01");
        policyStored.put("cluster_id", "cluster_01");
        policyStored.put("policy_name", "quota-expand-apr_01");
        policyStored.put("policy_desc", "Created by workspace quota approval");
        policyStored.put("match_expr", "user_id == 'u_app'");
        policyStored.put("priority", 10);
        policyStored.put("limit_bytes", 20_000);
        policyStored.put("soft_percent", 80);
        policyStored.put("hard_percent", 100);
        policyStored.put("source_order_num", "apr_01");
        policyStored.put("source", "approval");
        policyStored.put("enabled", true);
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(ORDER_TABLE), anyMap())).thenReturn(Optional.of(row));
        when(handler.get(eq(POLICY_TABLE), anyMap())).thenReturn(Optional.of(policyStored));
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of());
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalArgumentException("gw down"));
        ApprovalService svc = service(handler, List.of(), Map.of(), client, null);

        // When
        Map<String, Object> approved = svc.act("apr_01", "u_admin", "approve", "\u540c\u610f").orElseThrow();

        // Then
        assertThat(approved).containsEntry("status", "approved").containsEntry("policy_id", "qp_01");
        ArgumentCaptor<Map> body = ArgumentCaptor.forClass(Map.class);
        verify(client).gatewayRequest(eq("cluster_01"), eq("PUT"), eq("/api/v1/workspace-quota/policies"),
                body.capture());
        assertThat(body.getValue()).containsEntry("policy_name", "quota-expand-apr_01").doesNotContainKey("cluster_id");
        ArgumentCaptor<Map> update = ArgumentCaptor.forClass(Map.class);
        verify(handler).update(eq(ORDER_TABLE), anyMap(), update.capture());
        Map<String, Object> failedResult = (Map<String, Object>) update.getValue().get("result_data");
        assertThat(failedResult).containsEntry("sync_status", "failed").containsEntry("sync_detail", "gw down");

        // Given: sync retry path, the personal policy now exists
        Map<String, Object> failedRow = new LinkedHashMap<>(row);
        failedRow.put("status", "approved");
        failedRow.put("approver_id", "u_admin");
        failedRow.put("result_data", failedResult);
        Map<String, Object> existingPolicy = new LinkedHashMap<>(policyStored);
        existingPolicy.put("match_expr",
                "user_id == 'u_app' and group_id == 'g_sales' and bot_id == 'bot_writer'");
        existingPolicy.put("limit_bytes", 5_000);
        DbHandler retryHandler = mock(DbHandler.class);
        when(retryHandler.get(eq(ORDER_TABLE), anyMap())).thenReturn(Optional.of(failedRow));
        when(retryHandler.get(eq(POLICY_TABLE), anyMap())).thenReturn(Optional.of(policyStored));
        when(retryHandler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(existingPolicy));
        Client okClient = mock(Client.class);
        when(okClient.gatewayRequest(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Map.of("success_flag", true));
        ApprovalService retrySvc = service(retryHandler, List.of(), Map.of(), okClient, null);

        // When
        Map<String, Object> retried = retrySvc.act("apr_01", "u_admin", "approve", "\u91cd\u8bd5").orElseThrow();

        // Then
        assertThat(retried).containsEntry("status", "approved");
        ArgumentCaptor<Map> retryBody = ArgumentCaptor.forClass(Map.class);
        verify(okClient, times(1)).gatewayRequest(anyString(), anyString(), anyString(), retryBody.capture());
        assertThat(retryBody.getValue()).containsEntry("policy_name", "quota-expand-apr_01")
                .containsEntry("policy_id", "qp_01");
        verify(retryHandler).update(eq(POLICY_TABLE), eq(Map.of("policy_id", "qp_01")), anyMap());
        verify(retryHandler, never()).create(eq(POLICY_TABLE), anyMap());
        ArgumentCaptor<Map> retryUpdate = ArgumentCaptor.forClass(Map.class);
        verify(retryHandler).update(eq(ORDER_TABLE), anyMap(), retryUpdate.capture());
        Map<String, Object> retryResult = (Map<String, Object>) retryUpdate.getValue().get("result_data");
        assertThat(retryResult).containsEntry("sync_status", "success");
        assertThat(retryResult.get("sync_detail")).isEqualTo("{\"success_flag\": true}");
        assertThat(retryUpdate.getValue()).containsEntry("approver_id", "u_admin");
    }

    @Test
    void listMine_pendingOrder_includesCurrentApprovers() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(orderRow()));
        ApprovalService svc = service(handler, List.of("u_admin", "u_app"),
                Map.of("u_admin", "\u5e73\u53f0\u7ba1\u7406\u5458"), mock(Client.class), null);

        // When
        List<Map<String, Object>> items = svc.listMine("u_app");

        // Then
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("business_type", Service.WORKSPACE_QUOTA_EXPAND)
                .containsEntry("title", "Workspace expansion").containsEntry("latest_reject_comment", "");
        assertThat(((Map<?, ?>) items.get(0).get("apply_data")).get("requested_limit_bytes")).isEqualTo(20_000);
        assertThat(items.get(0).get("current_approvers"))
                .isEqualTo(List.of(Map.of("user_id", "u_admin", "display_name", "\u5e73\u53f0\u7ba1\u7406\u5458")));
    }

    @Test
    void listMine_rejectedOrder_includesLatestRejectComment() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(ORDER_TABLE), anyMap(), anyInt(), anyInt()))
                .thenReturn(List.of(orderRow("status", "rejected", "approver_id", "u_admin")));
        when(handler.listRecords(eq(RECORD_TABLE), anyMap(), anyInt(), anyInt())).thenReturn(List.of(
                Map.of("action", "reject", "comment", "\u914d\u989d\u8fc7\u5927",
                        "created_at", OffsetDateTime.of(2026, 3, 17, 11, 0, 0, 0, ZoneOffset.UTC)),
                Map.of("action", "reject", "comment", "\u8bf7\u964d\u4f4e\u76ee\u6807\u914d\u989d",
                        "created_at", OffsetDateTime.of(2026, 3, 17, 12, 0, 0, 0, ZoneOffset.UTC))));
        ApprovalService svc = service(handler, List.of("u_admin"),
                Map.of("u_admin", "\u5e73\u53f0\u7ba1\u7406\u5458"), mock(Client.class), null);

        // When
        List<Map<String, Object>> items = svc.listMine("u_app");

        // Then
        assertThat(items.get(0)).containsEntry("status", "rejected")
                .containsEntry("latest_reject_comment", "\u8bf7\u964d\u4f4e\u76ee\u6807\u914d\u989d")
                .containsEntry("current_approvers", List.of());
    }

    @Test
    void act_invalidAction_throwsValueError() {
        // Given
        ApprovalService svc = service(mock(DbHandler.class));

        // When / Then
        assertThatThrownBy(() -> svc.act("apr_01", "u_admin", "cancel", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("action must be approve or reject");
    }

    @Test
    void listOrders_invalidView_throwsValueError() {
        // Given
        ApprovalService svc = service(mock(DbHandler.class));

        // When / Then
        assertThatThrownBy(() -> svc.listOrders("u", null, "all", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("view must be todo or mine");
        assertThatThrownBy(() -> svc.listOrders("u", null, null, "done", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid approval status: done");
    }

    @Test
    void submitFromUserConsole_noEffectivePolicy_usesFallbackSnapshot() {
        // Given: no effective policy, so the 10 TiB fallback applies; the approver lacks approval:act
        WorkspaceQuotaPolicyService quota = mock(WorkspaceQuotaPolicyService.class);
        when(quota.effective(any(), any(), any(), any())).thenReturn(Optional.empty());
        ApprovalService svc = service(mock(DbHandler.class), List.of("u_other"), Map.of(), mock(Client.class),
                quota);

        // When / Then: validation reaches the approver check after the quota checks passed
        assertThatThrownBy(() -> svc.submitFromUserConsole("u_app", "g", "b", "c",
                Service.FALLBACK_LIMIT_BYTES + 1, "need", null, "u_admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("approver must hold approval:act permission");
        assertThatThrownBy(() -> svc.submitFromUserConsole("u_app", "g", "b", "c",
                Service.FALLBACK_LIMIT_BYTES, "need", null, "u_admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("requested_limit_bytes must be greater than current_limit_bytes");
    }

    // ------------------------------------------------------------------ SQLite-backed transactional paths

    /** Submission transactions, expiry and conditional transitions on a real SQLite database. */
    @Nested
    class OnSqlite {
        @TempDir
        Path dir;

        private SQLiteHandler handler;

        private SQLiteHandler handler() {
            if (handler == null) {
                handler = new SQLiteHandler(dir.resolve("approval.db").toString());
                handler.connect();
                handler.initTable(ApprovalModels.APPROVAL_ORDER_TABLE_DEF);
                handler.initTable(ApprovalModels.APPROVAL_RECORD_TABLE_DEF);
                handler.initTable(QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF);
            }
            return handler;
        }

        @AfterEach
        void close() {
            if (handler != null) {
                handler.disconnect();
            }
        }

        private ApprovalService svc() {
            return service(handler(), List.of("u_admin", "u_mgr"), Map.of(), mock(Client.class), null);
        }

        private void insert(Object... overrides) {
            Map<String, Object> row = orderRow(overrides);
            row.putIfAbsent("data", null);
            handler().create(ORDER_TABLE, row);
        }

        private Map<String, Object> stored(String orderNum) {
            return handler().get(ORDER_TABLE, Map.of("order_num", orderNum)).orElseThrow();
        }

        private long orderCount() {
            return handler().countRecords(ORDER_TABLE, Map.of());
        }

        @Test
        void submitWorkspaceQuotaExpand_cancelledOrderExists_reusesSameOrder() {
            // Given a cancelled order (withdrawn) of the same applicant and cluster
            insert("status", "cancelled", "approver_id", null);

            // When
            Map<String, Object> result = svc().submitWorkspaceQuotaExpand("u_app", "g_sales", "bot_writer",
                    "cluster_01", "wk", 5_000, 20_000, 4_000, "qp_01", "\u64a4\u56de\u540e\u518d\u63d0", "u_admin");

            // Then: the same order goes back to pending instead of a new one being created
            assertThat(result).isEqualTo(Map.of("order_num", "apr_01", "status", "pending"));
            assertThat(orderCount()).isEqualTo(1);
            Map<String, Object> row = stored("apr_01");
            assertThat(row).containsEntry("status", "pending").containsEntry("approver_id", "u_admin")
                    .containsEntry("reason", "\u64a4\u56de\u540e\u518d\u63d0").containsEntry("result_data", null);
            assertThat(((Map<?, ?>) row.get("apply_data")).get("workspace_key")).isEqualTo("wk");
        }

        @Test
        void submitWorkspaceQuotaExpand_rejectedAndCancelled_prefersRejected() {
            // Given an older cancelled order and a newer rejected one
            insert("order_num", "apr_cancel", "status", "cancelled");
            insert("order_num", "apr_reject", "status", "rejected");

            // When
            Map<String, Object> result = svc().submitWorkspaceQuotaExpand("u_app", "g_sales", "bot_writer",
                    "cluster_01", "wk", 5_000, 20_000, 0, "qp_01", "again", "u_admin");

            // Then
            assertThat(result).containsEntry("order_num", "apr_reject");
            assertThat(stored("apr_cancel")).containsEntry("status", "cancelled");
        }

        @Test
        void submitWorkspaceQuotaExpand_pendingExists_throwsWithExistingOrderNum() {
            // Given a pending expansion order
            insert("order_num", "apr_pending", "status", "pending");

            // When / Then
            assertThatThrownBy(() -> svc().submitWorkspaceQuotaExpand("u_app", "g_sales", "bot_writer",
                    "cluster_01", "wk", 5_000, 20_000, 0, "qp_01", "\u91cd\u590d\u63d0\u4ea4", "u_admin"))
                    .isInstanceOfSatisfying(PendingWorkspaceExpandExistsError.class, error -> {
                        assertThat(error).hasMessage(Service.PENDING_WORKSPACE_EXPAND_EXISTS);
                        assertThat(error.getOrderNum()).isEqualTo("apr_pending");
                        assertThat(error.getCode()).isEqualTo("pending_workspace_expand_exists");
                    });
            assertThat(orderCount()).isEqualTo(1);
        }

        @Test
        void submitWorkspaceQuotaExpand_noPriorOrder_createsPendingOrder() {
            // When
            Map<String, Object> result = svc().submitWorkspaceQuotaExpand(" u_app ", "", "bot_writer",
                    "cluster_01", "wk", 5_000, 20_000, 4_000, "qp_01", " reason ", "u_admin");

            // Then
            String orderNum = (String) result.get("order_num");
            assertThat(orderNum).startsWith("apr_").hasSize(36);
            Map<String, Object> row = stored(orderNum);
            assertThat(row).containsEntry("title", "Workspace expansion").containsEntry("applicant_id", "u_app")
                    .containsEntry("reason", "reason").containsEntry("status", "pending")
                    .containsEntry("business_type", Service.WORKSPACE_QUOTA_EXPAND)
                    .containsEntry("created_at", NOW);
            assertThat(((Map<?, ?>) row.get("apply_data")).get("usage_percent")).isEqualTo(80.0);
        }

        @Test
        void submitSkillUpload_sameOrderAgain_reusedAndGuarded() {
            // Given
            ApprovalService svc = svc();
            LocalDateTime expires = NOW.plusHours(1);
            Map<String, Object> apply = Map.of("skill_name", "foo", "digest", "d1");

            // When
            Map<String, Object> first = svc.submitSkillUpload("u_app", null, "bot", "cluster_01", "why", "u_admin",
                    apply, "upl_1", expires.atOffset(ZoneOffset.UTC));
            Map<String, Object> again = svc.submitSkillUpload("u_app", null, "bot", "cluster_01", "why", "u_admin",
                    apply, "upl_1", expires.atOffset(ZoneOffset.UTC));
            Map<String, Object> sameSkill = svc.submitSkillUpload("u_app", null, "bot", "cluster_01", "why",
                    "u_mgr", Map.of("skill_name", "foo", "digest", "d2"), "upl_2", expires.atOffset(ZoneOffset.UTC));

            // Then
            assertThat(first).containsEntry("order_num", "upl_1").containsEntry("status", "pending")
                    .containsEntry("reused", false).containsEntry("approver_id", "u_admin");
            assertThat(again).containsEntry("order_num", "upl_1").containsEntry("reused", true);
            assertThat(sameSkill).containsEntry("order_num", "upl_1").containsEntry("reused", true);
            assertThat(stored("upl_1")).containsEntry("title", "Upload skill foo").containsEntry("group_id", "")
                    .containsEntry("expires_at", expires);
            assertThat(svc.findActiveSkillUpload("u_app", "cluster_01", "bar", "d1"))
                    .hasValueSatisfying(hit -> assertThat(hit).containsEntry("order_num", "upl_1"));
            assertThatThrownBy(() -> svc.submitSkillUpload("u_other", null, "bot", "cluster_01", "why", "u_admin",
                    apply, "upl_1", expires.atOffset(ZoneOffset.UTC)))
                    .isInstanceOf(SecurityException.class)
                    .hasMessage("approval request belongs to another user");
        }

        @Test
        void submitSkillUpload_existingOrderExpired_throwsExpired() {
            // Given an expired pending skill upload order
            insert("order_num", "upl_old", "business_type", Service.SKILL_UPLOAD,
                    "apply_data", Map.of("skill_name", "foo"), "expires_at", NOW.minusMinutes(1));

            // When / Then
            assertThatThrownBy(() -> svc().submitSkillUpload("u_app", "", "bot", "cluster_01", "why", "u_admin",
                    Map.of("skill_name", "foo"), "upl_old", OffsetDateTime.now()))
                    .isInstanceOf(ApprovalOrderExpiredError.class)
                    .hasMessage("approval request has expired; please upload again");
        }

        @Test
        void act_expiredSkillUpload_marksExpiredAndThrows() {
            // Given an overdue pending skill upload order designated to u_admin
            insert("order_num", "upl_1", "business_type", Service.SKILL_UPLOAD, "approver_id", "u_admin",
                    "apply_data", Map.of("skill_name", "foo"), "expires_at", NOW);

            // When / Then
            assertThatThrownBy(() -> svc().act("upl_1", "u_admin", "approve", null))
                    .isInstanceOf(ApprovalOrderExpiredError.class)
                    .hasMessage("approval request has expired");
            assertThat(stored("upl_1")).containsEntry("status", "expired").containsEntry("updated_by", "system");
        }

        @Test
        void act_approveSkillUpload_advancesOrderAndRecords() {
            // Given
            insert("order_num", "upl_1", "business_type", Service.SKILL_UPLOAD, "approver_id", "u_admin",
                    "apply_data", Map.of("skill_name", "foo"), "expires_at", NOW.plusHours(1));

            // When
            Map<String, Object> result = svc().act("upl_1", "u_admin", "approve", "  ok  ").orElseThrow();

            // Then
            assertThat(result).containsEntry("status", "approved").containsEntry("policy_id", null);
            Map<String, Object> row = stored("upl_1");
            assertThat(row).containsEntry("status", "approved").containsEntry("finished_at", NOW)
                    .containsEntry("result_data", Map.of("install_status", "pending"));
            List<Map<String, Object>> records = handler().listRecords(RECORD_TABLE, Map.of("order_num", "upl_1"),
                    100, 0);
            assertThat(records).singleElement().satisfies(record -> {
                assertThat(record).containsEntry("action", "approve").containsEntry("comment", "ok")
                        .containsEntry("operator_id", "u_admin");
                assertThat((String) record.get("record_id")).startsWith("arr_");
            });
        }

        @Test
        @SuppressWarnings("unchecked")
        void act_rejectThenDetail_recordsRejection() {
            // Given
            insert("order_num", "apr_1", "approver_id", "u_admin");
            ApprovalService svc = svc();

            // When
            Map<String, Object> result = svc.act("apr_1", "u_admin", "reject", " too big ").orElseThrow();

            // Then
            assertThat(result).containsOnlyKeys("order_num", "status", "policy_id")
                    .containsEntry("order_num", "apr_1").containsEntry("status", "rejected")
                    .containsEntry("policy_id", null);
            Map<String, Object> detail = svc.getOrder("apr_1").orElseThrow();
            assertThat(detail).containsEntry("status", "rejected").containsEntry("result_data", null)
                    .containsEntry("created_at", "2026-03-17T10:00:00Z").containsEntry("expires_at", null);
            List<Map<String, Object>> records = (List<Map<String, Object>>) detail.get("records");
            assertThat(records).singleElement().satisfies(record -> assertThat(record)
                    .containsEntry("comment", "too big").containsEntry("created_at", "2026-03-17T10:00:00Z"));
            assertThat(svc.listMine("u_app").get(0)).containsEntry("latest_reject_comment", "too big");
            assertThatThrownBy(() -> svc.act("apr_1", "u_admin", "reject", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("only pending approval or failed approved sync can be acted on");
            assertThat(svc.getOrder("missing")).isEmpty();
            assertThat(svc.act("missing", "u_admin", "reject", null)).isEmpty();
        }

        @Test
        void expireOverdueOrders_overduePendingSkillUploads_expiredCount() {
            // Given one overdue, one future and one non-skill order
            insert("order_num", "upl_due", "business_type", Service.SKILL_UPLOAD, "expires_at", NOW.minusHours(1));
            insert("order_num", "upl_future", "business_type", Service.SKILL_UPLOAD, "expires_at", NOW.plusHours(1));
            insert("order_num", "apr_quota", "expires_at", NOW.minusHours(1));

            // When
            int expired = svc().expireOverdueOrders();

            // Then
            assertThat(expired).isEqualTo(1);
            assertThat(stored("upl_due")).containsEntry("status", "expired");
            assertThat(stored("upl_future")).containsEntry("status", "pending");
            assertThat(stored("apr_quota")).containsEntry("status", "pending");
        }

        @Test
        void listOrders_overdueSkillUpload_lazilyExpired() {
            // Given an overdue order
            insert("order_num", "upl_due", "business_type", Service.SKILL_UPLOAD, "approver_id", "u_admin",
                    "expires_at", NOW.minusHours(1));

            // When
            List<Map<String, Object>> items = svc().listOrders("u_admin", null, "todo", null, null);

            // Then: the read path persists and returns the expired state
            assertThat(items).singleElement().satisfies(item -> assertThat(item)
                    .containsEntry("status", "expired").containsEntry("expires_at", "2026-03-17T09:00:00Z"));
            assertThat(stored("upl_due")).containsEntry("status", "expired");
        }

        @Test
        void cancel_skillUploadOrNonPending_rejected() {
            // Given
            insert("order_num", "upl_1", "business_type", Service.SKILL_UPLOAD);
            insert("order_num", "apr_done", "status", "approved");
            ApprovalService svc = svc();

            // When / Then
            assertThatThrownBy(() -> svc.cancel("upl_1", "u_app")).isInstanceOf(SecurityException.class)
                    .hasMessage("skill upload requests cannot be cancelled");
            assertThatThrownBy(() -> svc.cancel("apr_done", "u_app")).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("only pending request can be cancelled");
            assertThat(svc.cancel("missing", "u_app")).isEmpty();
        }
    }

    @Test
    void identityUserUri_userIdWithSpace_percentEncodedLikeHttpx() {
        // Given a user id with a space and a non-ASCII letter (URI.create would throw)
        // When building the identity lookup URL
        URI uri = ApprovalService.identityUserUri("http://idp:8770", "john do\u00e9");

        // Then the id is percent-encoded as httpx sends it
        assertThat(uri.toString()).isEqualTo("http://idp:8770/v1/users/john%20do%C3%A9");
    }
}
