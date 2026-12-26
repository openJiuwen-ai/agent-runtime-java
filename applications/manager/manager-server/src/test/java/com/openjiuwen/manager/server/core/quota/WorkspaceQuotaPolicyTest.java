/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Tests for the module functions of manager_server/core/quota/workspace_quota_policy.py ({@link
 * WorkspaceQuotaPolicy}). Ports {@code test_select_effective_policy_uses_lowest_priority} of
 * tests/unit_tests/manager/test_workspace_quota_policy.py and pins the Python value semantics the port relies on.
 *
 * @since 2026-12-18
 */
class WorkspaceQuotaPolicyTest {
    private static Map<String, Object> row(String policyId, int priority, boolean enabled, Object matchExpr) {
        Map<String, Object> row = new HashMap<>();
        row.put("policy_id", policyId);
        row.put("priority", priority);
        row.put("enabled", enabled);
        row.put("match_expr", matchExpr);
        return row;
    }

    @Test
    void selectEffectivePolicy_severalMatches_usesLowestEnabledPriority() {
        // Given
        String exact = "user_id == 'u_123' and group_id == 'g_sales' and bot_id == 'bot_writer'";
        List<Map<String, Object>> rows = List.of(
                row("wide", 100, true, List.of()),
                row("org", 50, true, "group_id == 'g_sales'"),
                row("person", 10, true, exact),
                row("off", 1, false, exact));

        // When
        Optional<Map<String, Object>> chosen =
                WorkspaceQuotaPolicy.selectEffectivePolicy(rows, "u_123", "g_sales", "bot_writer");

        // Then
        assertThat(chosen).isPresent();
        assertThat(chosen.get().get("policy_id")).isEqualTo("person");
    }

    @Test
    void selectEffectivePolicy_samePriority_tieBrokenByPolicyId() {
        // Given
        List<Map<String, Object>> rows = List.of(row("b", -1, true, List.of()), row("a", -1, true, List.of()));

        // When / Then
        assertThat(WorkspaceQuotaPolicy.selectEffectivePolicy(rows, "u", "g", "b").get().get("policy_id"))
                .isEqualTo("a");
        assertThat(WorkspaceQuotaPolicy.selectEffectivePolicy(
                List.of(row("x", 1, true, "user_id == 'nobody'")), "u", "g", "b")).isEmpty();
    }

    @Test
    void selectEffectivePolicy_samePriorityNonBmpIds_tieBrokenByCodePoint() {
        // Given policy ids that UTF-16 order and Python code point order sort differently
        String emoji = "\uD83D\uDE00";
        String fullwidth = "\uFF01";
        List<Map<String, Object>> rows = new ArrayList<>(List.of(
                row("p_" + emoji, 5, true, List.of()), row("p_" + fullwidth, 5, true, List.of())));

        // When / Then: Python min by (priority, policy_id) picks 'p_\uff01'
        assertThat(WorkspaceQuotaPolicy.selectEffectivePolicy(rows, "u", "g", "b").get().get("policy_id"))
                .isEqualTo("p_" + fullwidth);
    }

    @Test
    void sortRows_textFieldWithNonBmpChars_ordersByCodePointBothDirections() {
        // Given rows whose policy_name differs only in a supplementary vs high-BMP character
        String emoji = "\uD83D\uDE00";
        String fullwidth = "\uFF01";
        Map<String, Object> high = row("p1", 1, true, List.of());
        high.put("policy_name", "n" + emoji);
        Map<String, Object> low = row("p2", 1, true, List.of());
        low.put("policy_name", "n" + fullwidth);
        List<Map<String, Object>> rows = new ArrayList<>(List.of(high, low));

        // When sorted ascending, then descending
        WorkspaceQuotaPolicy.sortRows(rows, "policy_name", "asc");
        List<Object> ascending = rows.stream().map(r -> r.get("policy_id")).toList();
        WorkspaceQuotaPolicy.sortRows(rows, "policy_name", "desc");
        List<Object> descending = rows.stream().map(r -> r.get("policy_id")).toList();

        // Then Python sorted(key=str) order: '\uff01' < '\U0001F600'
        assertThat(ascending).containsExactly("p2", "p1");
        assertThat(descending).containsExactly("p1", "p2");
    }

    @Test
    void sortRows_intFieldTieOnNonBmpPolicyIds_tieBrokenByCodePoint() {
        // Given equal priorities and policy ids with a supplementary vs high-BMP character
        List<Map<String, Object>> rows = new ArrayList<>(List.of(
                row("p_\uD83D\uDE00", 3, true, List.of()), row("p_\uFF01", 3, true, List.of())));

        // When
        WorkspaceQuotaPolicy.sortRows(rows, "priority", "asc");

        // Then
        assertThat(rows).extracting(r -> r.get("policy_id")).containsExactly("p_\uFF01", "p_\uD83D\uDE00");
    }

    @Test
    void policyDict_legacyRowWithoutSource_infersApprovalFromOrderNumber() {
        // Given: a legacy row (no source) with an order number and padded text
        Map<String, Object> legacy = new HashMap<>();
        legacy.put("policy_id", "p");
        legacy.put("cluster_id", "c");
        legacy.put("policy_name", "  name ");
        legacy.put("policy_desc", "   ");
        legacy.put("priority", -1);
        legacy.put("limit_bytes", 10L);
        legacy.put("soft_percent", 80);
        legacy.put("hard_percent", 100);
        legacy.put("source_order_num", " ORD-1 ");
        legacy.put("created_at", LocalDateTime.of(2026, 3, 17, 10, 5));
        legacy.put("updated_at", OffsetDateTime.of(2026, 3, 17, 10, 5, 0, 123_456_000, ZoneOffset.UTC));
        Map<String, Object> manual = new HashMap<>(legacy);
        manual.put("source", "MANUAL");

        // When
        Map<String, Object> out = WorkspaceQuotaPolicy.policyDict(legacy);
        Map<String, Object> manualOut = WorkspaceQuotaPolicy.policyDict(manual);

        // Then
        assertThat(out.get("source")).isEqualTo("approval");
        assertThat(out.get("source_order_num")).isEqualTo("ORD-1");
        assertThat(out.get("locked")).isEqualTo(true);
        assertThat(out.get("policy_name")).isEqualTo("name");
        assertThat(out.get("policy_desc")).isNull();
        assertThat(out.get("enabled")).isEqualTo(true);
        assertThat(out.get("created_at")).isEqualTo("2026-03-17T10:05:00Z");
        assertThat(out.get("updated_at")).isEqualTo("2026-03-17T10:05:00.123456Z");
        assertThat(manualOut.get("source")).isEqualTo("manual");
        assertThat(manualOut.get("source_order_num")).isNull();
        assertThat(manualOut.get("locked")).isEqualTo(false);
    }

    @Test
    void requirePercents_outOfRangeOrInverted_raisesPythonMessages() {
        assertThatThrownBy(() -> WorkspaceQuotaPolicy.requirePercents(-1, 50))
                .hasMessage("soft_percent and hard_percent must be between 0 and 100");
        assertThatThrownBy(() -> WorkspaceQuotaPolicy.requirePercents(80, 80))
                .hasMessage("hard_percent must be greater than soft_percent");
        WorkspaceQuotaPolicy.requirePercents(0, 100);
    }

    @Test
    void normalizePolicyNameAndDesc_lengthLimits_countCharacters() {
        assertThatThrownBy(() -> WorkspaceQuotaPolicy.normalizePolicyName("  "))
                .hasMessage("policy_name is required");
        assertThatThrownBy(() -> WorkspaceQuotaPolicy.normalizePolicyName("x".repeat(129)))
                .hasMessage("policy_name must be at most 128 characters");
        assertThat(WorkspaceQuotaPolicy.normalizePolicyName("\u540d".repeat(128))).hasSize(128);
        assertThatThrownBy(() -> WorkspaceQuotaPolicy.normalizePolicyDesc("d".repeat(513)))
                .hasMessage("policy_desc must be at most 512 characters");
        assertThat(WorkspaceQuotaPolicy.normalizePolicyDesc(" ")).isNull();
    }

    @Test
    void matchExprText_list_rendersLikeJsonDumps() {
        assertThat(WorkspaceQuotaPolicy.matchExprText(null)).isEmpty();
        assertThat(WorkspaceQuotaPolicy.matchExprText(List.of(" a ", " "))).isEqualTo("a");
        assertThat(WorkspaceQuotaPolicy.matchExprText(List.of("user_id == 'u'", "\u7ec4")))
                .isEqualTo("[\"user_id == 'u'\", \"\u7ec4\"]");
    }

    @Test
    void matchesSearch_numericAndNullFields_useInterpreterStrings() {
        // Given
        Map<String, Object> policy = row("p1", 42, true, null);
        policy.put("limit_bytes", 2048L);
        policy.put("hard_percent", null);

        // When / Then: a present None value is searchable as "None" (str(None)), like Python
        assertThat(WorkspaceQuotaPolicy.matchesSearch(policy, "204")).isTrue();
        assertThat(WorkspaceQuotaPolicy.matchesSearch(policy, "none")).isTrue();
        assertThat(WorkspaceQuotaPolicy.matchesSearch(policy, "zzz")).isFalse();
    }
}
