/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.ackingClient;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.fixedClock;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleCreateBody;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleOut;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Port of the {@code LogMaskingRuleService} unit cases of tests/unit_tests/manager/test_log_masking.py (source,
 * fingerprint, unique enabled priority). The REST cases live in {@code ApplicationConfigRoutersTest}.
 *
 * @since 2026-12-18
 */
class LogMaskingRuleServiceTest {
    private static final String TABLE = "log_masking_rule";

    private static Map<String, Object> ruleRow(String ruleId, long priority, boolean enabled,
            boolean withFingerprint) {
        return row("id", 1, "cluster_id", "sp-rest", "rule_id", ruleId, "rule_name", "test", "description", null,
                "pattern", "secret=\\d+", "replacement", "******", "priority", priority, "with_fingerprint",
                withFingerprint, "source", "custom", "enabled", enabled, "data", null, "created_at", null,
                "updated_at", null);
    }

    private static LogMaskingRuleCreateBody createBody(String name, String pattern, long priority, boolean enabled,
            boolean withFingerprint) {
        return new LogMaskingRuleCreateBody(name, null, pattern, null, priority, withFingerprint, enabled, null);
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }

    @Test
    void create_restBody_alwaysSetsSourceCustom() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any(), anyInt(), anyInt())).thenReturn(List.of());
        when(handler.create(eq(TABLE), any())).thenReturn(ruleRow("custom-rule-1", 5, true, false));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, ackingClient(), fixedClock());

        // When
        LogMaskingRuleOut out = svc.create("sp-rest", createBody("test", "secret=\\d+", 5, true, false));

        // Then
        assertThat(out.source()).isEqualTo("custom");
        assertThat(out.withFingerprint()).isFalse();
        ArgumentCaptor<Map<String, Object>> payload = mapCaptor();
        verify(handler).create(eq(TABLE), payload.capture());
        assertThat(payload.getValue().get("source")).isEqualTo("custom");
        assertThat(payload.getValue().get("with_fingerprint")).isEqualTo(false);
    }

    @Test
    void create_duplicateEnabledPriority_rejectedBeforeGateway() {
        // Given an enabled rule with the same priority
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.listRecords(eq(TABLE), any(), anyInt(), anyInt()))
                .thenReturn(List.of(row("rule_id", "existing", "priority", 5, "enabled", true)));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.create("sp-rest", createBody("dup", "secret=\\d+", 5, true, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("priority");
        verifyNoInteractions(client);
        verify(handler, never()).create(anyString(), any());
    }

    @Test
    void create_samePriorityOnlyOnDisabledRule_allowed() {
        // Given the DB filters on enabled=True, so a disabled rule is not returned
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any(), anyInt(), anyInt())).thenReturn(List.of());
        when(handler.create(eq(TABLE), any())).thenReturn(ruleRow("new-rule", 5, true, false));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, ackingClient(), fixedClock());

        // When
        LogMaskingRuleOut out = svc.create("sp-rest", createBody("dup-ok", "secret=\\d+", 5, true, false));

        // Then the uniqueness check filtered on the cluster and enabled rules
        assertThat(out.priority()).isEqualTo(5);
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", "sp-rest");
        filters.put("enabled", true);
        verify(handler).listRecords(TABLE, filters, LogMaskingRule.LIST_ALL_CAP, 0);
        verify(handler).create(eq(TABLE), any());
    }

    @Test
    void create_disabledRule_skipsPriorityCheck() {
        // Given an enabled rule with the same priority
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any(), anyInt(), anyInt()))
                .thenReturn(List.of(row("rule_id", "existing", "priority", 5, "enabled", true)));
        when(handler.create(eq(TABLE), any())).thenReturn(ruleRow("disabled-rule", 5, false, false));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, ackingClient(), fixedClock());

        // When
        LogMaskingRuleOut out = svc.create("sp-rest", createBody("dup-disabled", "secret=\\d+", 5, false, false));

        // Then
        assertThat(out.enabled()).isFalse();
        assertThat(out.priority()).isEqualTo(5);
        verify(handler, never()).listRecords(anyString(), any(), anyInt(), anyInt());
        verify(handler).create(eq(TABLE), any());
    }

    @Test
    void update_enabledPriorityCollision_rejectedBeforeGateway() {
        // Given a stored enabled rule at priority 8 and another enabled rule at priority 5
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(ruleRow("custom-rule-2", 8, true, false)));
        when(handler.listRecords(eq(TABLE), any(), anyInt(), anyInt()))
                .thenReturn(List.of(row("rule_id", "other", "priority", 5, "enabled", true)));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, client, fixedClock());
        LogMaskingRuleUpdateBody body = new LogMaskingRuleUpdateBody();
        body.setPriority(5L);

        // When / Then
        assertThatThrownBy(() -> svc.update("sp-rest", "custom-rule-2", body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("priority");
        verifyNoInteractions(client);
        verify(handler, never()).update(anyString(), any(), any());
    }

    @Test
    void createAndUpdate_withFingerprint_roundTrips() {
        // Given
        Map<String, Object> created = ruleRow("custom-rule-fp", 5, true, true);
        Map<String, Object> patchedRow = new LinkedHashMap<>(created);
        patchedRow.put("with_fingerprint", false);
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(TABLE), any(), anyInt(), anyInt())).thenReturn(List.of());
        when(handler.create(eq(TABLE), any())).thenReturn(created);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(created));
        when(handler.update(eq(TABLE), any(), any())).thenReturn(Optional.of(patchedRow));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, ackingClient(), fixedClock());

        // When
        LogMaskingRuleOut out = svc.create("sp-rest", createBody("fp-rule", "token=\\S+", 5, true, true));
        LogMaskingRuleUpdateBody body = new LogMaskingRuleUpdateBody();
        body.setWithFingerprint(false);
        Optional<LogMaskingRuleOut> patched = svc.update("sp-rest", "custom-rule-fp", body);

        // Then
        assertThat(out.withFingerprint()).isTrue();
        ArgumentCaptor<Map<String, Object>> createPayload = mapCaptor();
        verify(handler).create(eq(TABLE), createPayload.capture());
        assertThat(createPayload.getValue().get("with_fingerprint")).isEqualTo(true);
        assertThat(patched).hasValueSatisfying(rule -> assertThat(rule.withFingerprint()).isFalse());
        ArgumentCaptor<Map<String, Object>> updates = mapCaptor();
        verify(handler).update(eq(TABLE), any(), updates.capture());
        assertThat(updates.getValue().get("with_fingerprint")).isEqualTo(false);
    }

    @Test
    void update_sourceField_droppedFromPushAndDb() {
        // Given an update dump that carries "source"
        Map<String, Object> existing = ruleRow("custom-rule-1", 5, true, false);
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(existing));
        when(handler.update(eq(TABLE), any(), any())).thenReturn(Optional.of(existing));
        LogMaskingRuleUpdateBody body = mock(LogMaskingRuleUpdateBody.class);
        when(body.modelDumpExcludeUnset()).thenReturn(row("enabled", false, "source", "builtin"));
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, client, fixedClock());

        // When
        svc.update("sp-rest", "custom-rule-1", body);

        // Then
        ArgumentCaptor<Map<String, Object>> push = mapCaptor();
        verify(client).gatewayRequest(eq("sp-rest"), eq("PATCH"), eq("/api/v1/log-masking-rules/custom-rule-1"),
                push.capture());
        assertThat(push.getValue()).doesNotContainKey("source");
        ArgumentCaptor<Map<String, Object>> updates = mapCaptor();
        verify(handler).update(eq(TABLE), any(), updates.capture());
        assertThat(updates.getValue()).doesNotContainKey("source");
    }

    @Test
    void delete_missingRule_throwsNotFound() {
        // Given no stored rule
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());
        LogMaskingRuleService svc = new LogMaskingRuleService(handler, mock(Client.class), fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.delete("sp-rest", "missing"))
                .hasMessage("log masking rule not found");
    }
}
