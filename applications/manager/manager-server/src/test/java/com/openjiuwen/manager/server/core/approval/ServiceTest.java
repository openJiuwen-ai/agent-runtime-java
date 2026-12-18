/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.approval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of the pure helpers ported from manager_server/core/approval/service.py (module-level functions used by
 * tests/unit_tests/manager/test_approval.py through the service).
 *
 * @since 2026-12-18
 */
class ServiceTest {
    private static final Instant NOW = Instant.parse("2026-03-17T10:00:00Z");

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }

    @Test
    void jsonValue_jsonText_parsedLikeJsonLoads() {
        // Given JSON text, a scalar string and text with trailing tokens
        // When / Then: parsed like json.loads; non-JSON strings are returned unchanged
        assertThat(Service.jsonValue("{\"a\": 1}", null)).isEqualTo(Map.of("a", 1));
        assertThat(Service.jsonValue("user_id == 'u'", null)).isEqualTo("user_id == 'u'");
        assertThat(Service.jsonValue("1 apple", null)).isEqualTo("1 apple");
        assertThat(Service.jsonValue("", null)).isEqualTo("");
        assertThat(Service.jsonValue(null, "dflt")).isEqualTo("dflt");
        assertThat(Service.jsonValue(List.of(1), null)).isEqualTo(List.of(1));
    }

    @Test
    void isoDatetime_naiveAndAware_formatsWithZSuffix() {
        // Given naive and UTC-aware datetimes
        // When / Then: Python iso_datetime renders UTC with a trailing Z, microseconds only when set
        assertThat(Service.isoDatetime(LocalDateTime.of(2026, 3, 17, 10, 0))).contains("2026-03-17T10:00:00Z");
        assertThat(Service.isoDatetime(OffsetDateTime.of(2026, 3, 17, 10, 0, 0, 123_456_000, ZoneOffset.UTC)))
                .contains("2026-03-17T10:00:00.123456Z");
        assertThat(Service.isoDatetime(OffsetDateTime.of(2026, 3, 17, 10, 0, 0, 0, ZoneOffset.ofHours(8))))
                .contains("2026-03-17T10:00:00+08:00");
        assertThat(Service.isoDatetime(null)).isEmpty();
    }

    @Test
    void skillUploadOrderActive_statusesAndExpiry_matchPythonRules() {
        // Given skill upload rows in various states
        Map<String, Object> pending = row("status", "pending", "expires_at", null);
        Map<String, Object> expired = row("status", "pending", "expires_at", "2026-03-17T09:00:00+00:00");
        Map<String, Object> installed = row("status", "approved", "result_data", "{\"install_status\": \"installed\"}");
        Map<String, Object> approved = row("status", "approved", "result_data", Map.of("install_status", "pending"));
        Map<String, Object> rejected = row("status", "rejected");

        // When / Then
        assertThat(Service.skillUploadOrderActive(pending, NOW)).isTrue();
        assertThat(Service.skillUploadOrderActive(expired, NOW)).isFalse();
        assertThat(Service.skillUploadOrderActive(installed, NOW)).isFalse();
        assertThat(Service.skillUploadOrderActive(approved, NOW)).isTrue();
        assertThat(Service.skillUploadOrderActive(rejected, NOW)).isFalse();
    }

    @Test
    void skillUploadOrderExpired_onlyPendingSkillUploadPastDeadline_true() {
        // Given rows around the deadline
        Map<String, Object> due = row("business_type", Service.SKILL_UPLOAD, "status", "pending",
                "expires_at", LocalDateTime.of(2026, 3, 17, 10, 0));
        Map<String, Object> future = row("business_type", Service.SKILL_UPLOAD, "status", "pending",
                "expires_at", LocalDateTime.of(2026, 3, 17, 10, 1));
        Map<String, Object> quota = row("business_type", Service.WORKSPACE_QUOTA_EXPAND, "status", "pending",
                "expires_at", LocalDateTime.of(2026, 3, 17, 9, 0));

        // When / Then: expires_at <= now counts as expired
        assertThat(Service.skillUploadOrderExpired(due, NOW)).isTrue();
        assertThat(Service.skillUploadOrderExpired(future, NOW)).isFalse();
        assertThat(Service.skillUploadOrderExpired(quota, NOW)).isFalse();
    }

    @Test
    void skillUploadOrderMatches_sameNameOrDigest_true() {
        // Given an order for skill foo with digest d1
        Map<String, Object> order = row("apply_data", Map.of("skill_name", "foo", "digest", "d1"));

        // When / Then
        assertThat(Service.skillUploadOrderMatches(order, "foo", "other")).isTrue();
        assertThat(Service.skillUploadOrderMatches(order, "bar", "d1")).isTrue();
        assertThat(Service.skillUploadOrderMatches(order, "bar", "")).isFalse();
        assertThat(Service.skillUploadOrderMatches(row("apply_data", "[1]"), "foo", "d1")).isFalse();
    }

    @Test
    void personalMatchExpr_quotesInValues_escaped() {
        // Given values with quotes and backslashes
        String expr = Service.personalMatchExpr("u'1", "g\\1", "b");

        // Then
        assertThat(expr).isEqualTo("user_id == 'u\\'1' and group_id == 'g\\\\1' and bot_id == 'b'");
    }

    @Test
    void hashedWorkspaceKey_blankParts_usesDefaultKey() {
        // When / Then: md5 hex of the concatenation, default_workspace_key when blank
        assertThat(Service.hashedWorkspaceKey("", " ", "")).isEqualTo("d09d0b009458b9ad013d020f1c38bbec");
        assertThat(Service.hashedWorkspaceKey("g", "b", "u")).isEqualTo("83d706e26da9516517e06dc9a7316aa0");
        assertThat(Service.hashedWorkspaceKey("", "", "abc")).isEqualTo("900150983cd24fb0d6963f7d28e17f72");
    }

    @Test
    void orderSearchBlob_businessTypeAliases_included() {
        // Given a skill upload order
        Map<String, Object> skill = row("order_num", "APR_1", "title", "T", "reason", "R",
                "business_type", Service.SKILL_UPLOAD, "apply_data", "{\"skill_name\": \"Foo-Skill\"}");
        Map<String, Object> quota = row("order_num", "apr_2", "business_type", Service.WORKSPACE_QUOTA_EXPAND);

        // Then: lower-cased, with zh/en title aliases and the skill name
        assertThat(Service.orderSearchBlob(skill))
                .isEqualTo("apr_1 t r \u4e0a\u4f20\u6280\u80fd upload skill foo-skill");
        assertThat(Service.orderSearchBlob(quota))
                .isEqualTo("apr_2   \u5de5\u4f5c\u533a\u6269\u5bb9 workspace expansion");
        assertThat(Service.filterOrdersBySearch(List.of(skill, quota), "  ")).hasSize(2);
        assertThat(Service.filterOrdersBySearch(List.of(skill, quota), "WORKSPACE")).containsExactly(quota);
    }

    @Test
    void isTodoForOperator_designatedNotApplicant_true() {
        // When / Then
        assertThat(Service.isTodoForOperator(row("applicant_id", "u1", "approver_id", " u2 "), "u2")).isTrue();
        assertThat(Service.isTodoForOperator(row("applicant_id", "u2", "approver_id", "u2"), "u2")).isFalse();
        assertThat(Service.isTodoForOperator(row("applicant_id", "u1", "approver_id", null), "u2")).isFalse();
    }

    @Test
    void policyOut_missingSourceWithOrder_approvalSource() {
        // Given a stored policy without a source but with a source order
        Map<String, Object> policy = row("policy_id", "qp", "cluster_id", "c", "policy_name", " n ",
                "policy_desc", "  ", "match_expr", "user_id == 'u'", "priority", 10, "limit_bytes", 5,
                "soft_percent", 80, "hard_percent", 100, "source", "", "source_order_num", "apr_1", "enabled", 1);

        // When
        Map<String, Object> out = Service.policyOut(policy);

        // Then
        assertThat(out).containsEntry("policy_name", "n").containsEntry("policy_desc", null)
                .containsEntry("match_expr", "user_id == 'u'").containsEntry("source", "approval")
                .containsEntry("enabled", true).containsEntry("limit_bytes", 5L);
    }

    @Test
    void isRetryableTransactionError_knownConflicts_true() {
        // When / Then: serialization failure, deadlock, MySQL lock errors and SQLite locks are retryable
        assertThat(Service.isRetryableTransactionError(new SQLException("x", "40001"))).isTrue();
        assertThat(Service.isRetryableTransactionError(new SQLException("x", "40P01"))).isTrue();
        assertThat(Service.isRetryableTransactionError(new SQLException("x", "HY000", 1213))).isTrue();
        assertThat(Service.isRetryableTransactionError(new SQLException("[SQLITE_BUSY] database is locked")))
                .isTrue();
        assertThat(Service.isRetryableTransactionError(new SQLException("syntax error", "42000", 1064)))
                .isFalse();
    }
}
