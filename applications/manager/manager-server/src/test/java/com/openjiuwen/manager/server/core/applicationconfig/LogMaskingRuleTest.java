/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.fixedClock;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Port of the seed and Gateway sync cases of tests/unit_tests/manager/test_log_masking.py
 * ({@code seed_builtin_log_masking_rules}, {@code push_log_masking_rules_sync_to_gateway}).
 *
 * @since 2026-12-18
 */
class LogMaskingRuleTest {
    private static final String TABLE = "log_masking_rule";

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }

    @Test
    void seedBuiltinLogMaskingRules_emptyTable_writesMissingRows() {
        // Given no stored rules and a create that echoes the payload
        String clusterId = "sp-test-seed";
        List<Map<String, Object>> seeds = LogMaskingRule.builtinSeedRows(clusterId);
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any())).thenReturn(List.of());
        when(handler.create(eq(TABLE), any())).thenAnswer(inv -> {
            Map<String, Object> created = new HashMap<>(inv.getArgument(1));
            created.put("id", 1);
            return created;
        });

        // When
        int created = new LogMaskingRule(mock(Client.class), fixedClock())
                .seedBuiltinLogMaskingRules(handler, clusterId);

        // Then
        assertThat(created).isEqualTo(seeds.size());
        Map<String, Map<String, Object>> byId = new HashMap<>();
        seeds.forEach(seed -> byId.put((String) seed.get("rule_id"), seed));
        assertThat(byId.get("builtin_email").get("with_fingerprint")).isEqualTo(false);
        assertThat(byId.get("builtin_kv_sensitive").get("with_fingerprint")).isEqualTo(true);
        ArgumentCaptor<Map<String, Object>> payloads = mapCaptor();
        verify(handler, times(seeds.size())).create(eq(TABLE), payloads.capture());
        Set<Object> createdIds = new HashSet<>();
        for (Map<String, Object> payload : payloads.getAllValues()) {
            createdIds.add(payload.get("rule_id"));
            assertThat(payload.get("source")).isEqualTo("builtin");
            assertThat(payload.get("cluster_id")).isEqualTo(clusterId);
        }
        assertThat(createdIds).contains("builtin_kv_sensitive");
    }

    @Test
    void seedBuiltinLogMaskingRules_existingRule_isIdempotent() {
        // Given one built-in rule already stored
        String clusterId = "sp-test-seed";
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any())).thenReturn(List.of(row("rule_id", "builtin_kv_sensitive")));
        when(handler.create(eq(TABLE), any())).thenAnswer(inv -> new HashMap<>(inv.getArgument(1)));

        // When
        int created = new LogMaskingRule(mock(Client.class), fixedClock())
                .seedBuiltinLogMaskingRules(handler, clusterId);

        // Then
        assertThat(created).isEqualTo(LogMaskingRule.builtinSeedRows(clusterId).size() - 1);
        ArgumentCaptor<Map<String, Object>> payloads = mapCaptor();
        verify(handler, atLeastOnce()).create(eq(TABLE), payloads.capture());
        assertThat(payloads.getAllValues()).noneMatch(p -> "builtin_kv_sensitive".equals(p.get("rule_id")));
    }

    @Test
    void seedBuiltinLogMaskingRules_blankClusterId_returnsZero() {
        // Given / When / Then
        DbHandler handler = mock(DbHandler.class);
        assertThat(new LogMaskingRule(mock(Client.class), fixedClock()).seedBuiltinLogMaskingRules(handler, " "))
                .isZero();
        verifyNoInteractions(handler);
    }

    @Test
    void pushLogMaskingRulesSyncToGateway_oneRow_postsRuleWithoutIds() {
        // Given one stored rule
        Map<String, Object> stored = row("id", 1, "cluster_id", "sp-sync", "rule_id", "builtin_email",
                "rule_name", "Email", "description", null, "pattern", "\\b[a-z]+@example\\.com\\b",
                "replacement", "******", "priority", 30, "source", "builtin", "enabled", true, "data", null,
                "created_at", null, "updated_at", null);
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.listRecords(eq(TABLE), any())).thenReturn(List.of(stored));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenReturn(Map.of("success_flag", true));

        // When
        Map<String, Object> ack = new LogMaskingRule(client, fixedClock())
                .pushLogMaskingRulesSyncToGateway(handler, "sp-sync");

        // Then
        assertThat(ack.get("success_flag")).isEqualTo(true);
        ArgumentCaptor<Map<String, Object>> rule = mapCaptor();
        verify(client).gatewayRequest(eq("sp-sync"), eq("POST"), eq("/api/v1/log-masking-rules"), rule.capture());
        assertThat(rule.getValue().get("rule_id")).isEqualTo("builtin_email");
        assertThat(rule.getValue()).doesNotContainKeys("id", "cluster_id", "created_at", "updated_at");
        assertThat(rule.getValue().get("with_fingerprint")).isEqualTo(false);
    }

    @Test
    void pushLogMaskingRulesSyncToGateway_noRows_returnsSyncedZero() {
        // Given no stored rules
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any())).thenReturn(List.of());

        // When
        Map<String, Object> ack = new LogMaskingRule(mock(Client.class), fixedClock())
                .pushLogMaskingRulesSyncToGateway(handler, "sp-sync");

        // Then
        assertThat(ack).isEqualTo(row("success_flag", true, "result", row("synced", 0), "transport", "http"));
    }

    @Test
    void matchesSearch_priorityAndCaseInsensitive_matches() {
        // Given a row
        Map<String, Object> stored = row("rule_id", "r1", "rule_name", "Order Number", "priority", 60,
                "source", "custom");

        // When / Then
        assertThat(LogMaskingRule.matchesSearch(stored, " order ")).isTrue();
        assertThat(LogMaskingRule.matchesSearch(stored, "60")).isTrue();
        assertThat(LogMaskingRule.matchesSearch(stored, "builtin")).isFalse();
        assertThat(LogMaskingRule.matchesSearch(stored, "  ")).isTrue();
    }
}
