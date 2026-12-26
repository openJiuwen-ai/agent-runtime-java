/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.authz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Port of tests/unit_tests/manager/test_identity_reference_count.py (match_expr helpers and reference counting).
 *
 * <p>The Python fake handler is mirrored by a Mockito mock whose default answer dispatches every
 * {@code listRecords} overload to one table-to-rows function.
 *
 * @since 2026-12-18
 */
class IdentityReferenceCountTest {
    private final List<Map<String, Object>> grantFilters = new ArrayList<>();

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private DbHandler fakeHandler(BiFunction<String, Map<String, Object>, List<Map<String, Object>>> rows) {
        return mock(DbHandler.class, invocation -> {
            if (!"listRecords".equals(invocation.getMethod().getName())) {
                throw new UnsupportedOperationException(invocation.getMethod().getName());
            }
            String table = invocation.getArgument(0);
            Map<String, Object> filters = (Map<String, Object>) invocation.getArgument(1);
            if ("instance_grant".equals(table)) {
                grantFilters.add(filters);
            }
            return rows.apply(table, filters);
        });
    }

    @Test
    void matchExprMentionsValue_groupInAndEq_matchesPython() {
        // Given / When / Then: in-lists, equality and negative comparisons all mention the literal
        assertThat(MatchExpr.matchExprMentionsValue("group_id in ('swarm', 'other')", "group_id", "swarm")).isTrue();
        assertThat(MatchExpr.matchExprMentionsValue("group_id == 'swarm'", "group_id", "swarm")).isTrue();
        assertThat(MatchExpr.matchExprMentionsValue("group_id in ('other')", "group_id", "swarm")).isFalse();
        assertThat(MatchExpr.matchExprMentionsValue("group_id not in ('swarm')", "group_id", "swarm")).isTrue();
    }

    @Test
    void iterEqualityBinds_negativeComparison_ignored() {
        // Given
        String expr = "group_id not in ('swarm') or user_id == 'u1'";

        // When
        List<Map.Entry<String, String>> binds = MatchExpr.iterEqualityBinds(expr);

        // Then
        assertThat(binds).contains(Map.entry("user_id", "u1")).doesNotContain(Map.entry("group_id", "swarm"));
    }

    @Test
    void iterFieldLiterals_inList_includesEveryLiteral() {
        // Given / When
        List<Map.Entry<String, String>> literals = MatchExpr.iterFieldLiterals("group_id in ['swarm', 'ops']",
                Set.of("group_id"));

        // Then
        assertThat(literals).contains(Map.entry("group_id", "swarm"), Map.entry("group_id", "ops"));
    }

    @Test
    void countOrgReferences_rowsInEverySource_sumsMatchingRows() {
        // Given grants and match_expr rows mentioning group "swarm" in several tables
        DbHandler handler = fakeHandler((table, filters) -> switch (table) {
            case "instance_grant" -> List.of(row("id", 1), row("id", 2));
            case "instance_agent_resource" -> List.of(
                    row("id", 1, "match_expr", "group_id in ('swarm')"),
                    row("id", 2, "match_expr", "user_id == 'alice'"));
            case "instance_service_resource" -> List.of(row("id", 1, "match_expr", "group_id == 'other'"));
            case "workspace_quota_policy" -> List.of(row("id", 1, "match_expr", "group_id in ('swarm')"));
            default -> List.of();
        });

        // When
        Map<String, Object> result = new IdentityReferenceCount().countOrgReferences(handler, "swarm");

        // Then
        assertThat(grantFilters).singleElement().satisfies(f -> {
            assertThat(f.get("subject_type")).isEqualTo("org");
            assertThat(f.get("subject_id")).isEqualTo("swarm");
        });
        assertThat(result.get("group_id")).isEqualTo("swarm");
        assertThat(result.get("instance_grants")).isEqualTo(2);
        assertThat(result.get("agent_resources")).isEqualTo(1);
        assertThat(result.get("service_resources")).isEqualTo(0);
        assertThat(result.get("workspace_quota_policies")).isEqualTo(1);
        assertThat(result.get("team_quota_policies")).isEqualTo(0);
        assertThat(result.get("total")).isEqualTo(4);
        assertThat(result.keySet()).containsExactly("group_id", "total", "instance_grants", "agent_resources",
                "service_resources", "workspace_quota_policies", "team_quota_policies");
    }

    @Test
    void countUserReferences_rowsInEverySource_sumsMatchingRows() {
        // Given grants and match_expr rows mentioning user "alice"
        DbHandler handler = fakeHandler((table, filters) -> switch (table) {
            case "instance_grant" -> List.of(row("id", 1));
            case "instance_agent_resource" -> List.of(
                    row("id", 1, "match_expr", "user_id in ('alice', 'bob')"),
                    row("id", 2, "match_expr", "group_id == 'swarm'"));
            case "team_quota_policy" -> List.of(row("id", 1, "match_expr", "user_id == 'alice'"));
            default -> List.of();
        });

        // When
        Map<String, Object> result = new IdentityReferenceCount().countUserReferences(handler, "alice");

        // Then
        assertThat(grantFilters).singleElement().satisfies(f -> {
            assertThat(f.get("subject_type")).isEqualTo("user");
            assertThat(f.get("subject_id")).isEqualTo("alice");
        });
        assertThat(result.get("user_id")).isEqualTo("alice");
        assertThat(result.get("instance_grants")).isEqualTo(1);
        assertThat(result.get("agent_resources")).isEqualTo(1);
        assertThat(result.get("team_quota_policies")).isEqualTo(1);
        assertThat(result.get("total")).isEqualTo(3);
    }

    @Test
    void countUserReferences_paddedId_stripsBeforeQuerying() {
        // Given a padded user id
        DbHandler handler = fakeHandler((table, filters) -> List.of());

        // When
        Map<String, Object> result = new IdentityReferenceCount().countUserReferences(handler, "  alice ");

        // Then
        assertThat(result.get("user_id")).isEqualTo("alice");
        assertThat(grantFilters).singleElement().satisfies(f -> assertThat(f.get("subject_id")).isEqualTo("alice"));
        assertThat(result.get("total")).isEqualTo(0);
    }

    @Test
    void countOrgReferences_blankId_throwsRequired() {
        // Given a blank group id
        DbHandler handler = fakeHandler((table, filters) -> List.of());

        // When / Then
        assertThatThrownBy(() -> new IdentityReferenceCount().countOrgReferences(handler, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("group_id is required");
        assertThatThrownBy(() -> new IdentityReferenceCount().countUserReferences(handler, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("user_id is required");
    }
}
