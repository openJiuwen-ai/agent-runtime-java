/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.ack;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.ackingClient;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.fixedClock;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.audit.FormatSpec;
import com.openjiuwen.runtime.foundation.audit.Schema;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

/**
 * Port of tests/unit_tests/manager/test_audit_log_config.py (pre-check, CRUD, Gateway push).
 *
 * <p>{@code test_sync_data_includes_audit_log_push} belongs to {@code instance_data_lifecycle} and is not ported
 * here.
 *
 * @since 2026-12-18
 */
class AuditLogConfigServiceTest {
    private static final String TABLE = "audit_log_config";

    private static Map<String, Object> validPayload(Object... overrides) {
        FormatSpec fmt = Schema.defaultFormat();
        Map<String, Object> format = new LinkedHashMap<>();
        format.put("schema_version", fmt.schemaVersion());
        format.put("header_fields", new ArrayList<>(fmt.headerFields()));
        format.put("content_fields", new ArrayList<>(fmt.contentFields()));
        format.put("required_fields", new ArrayList<>(fmt.requiredFields()));
        format.put("placeholder", fmt.placeholder());
        format.put("timestamp_format", fmt.timestampFormat());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("format", format);
        data.put("otel", row("enabled", true, "endpoint", "http://collector:4317", "protocol", "grpc",
                "headers", row("a", "b")));
        data.put("ntp", row("servers", new ArrayList<>(List.of("ntp-a")), "sync_interval", "300s",
                "max_offset_ms", 500, "failover", true));
        data.put("data_center", "N");
        data.put("system_code", "99900180001");
        data.put("node", "10.0.0.1:8080");
        data.putAll(row(overrides));
        return data;
    }

    private static Map<String, Object> storedRow(int revision, Object body) {
        return row("id", 1, "cluster_id", "jid-1", "schema_version", "1.0.0", "otel_enabled", true,
                "otel_endpoint", "http://collector:4317", "otel_protocol", "grpc", "data_center", "N",
                "system_code", "99900180001", "node", "10.0.0.1:8080", "ntp_servers", List.of("ntp-a"),
                "ntp_sync_interval", "300s", "ntp_max_offset_ms", 500, "ntp_failover", true, "body", body,
                "source", "manager", "revision", revision, "created_at", null, "updated_at", null);
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }

    @Test
    void upsert_newRow_pushesGatewayBeforeCreate() {
        // Given no stored row and a create that returns the stored row
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());
        when(handler.create(eq(TABLE), any())).thenReturn(
                storedRow(1, row("format", Map.of(), "otel", Map.of(), "ntp", Map.of(), "data_center", "N")));
        AuditLogConfigService svc = new AuditLogConfigService(handler, client, fixedClock());

        // When
        Map<String, Object> result = svc.upsert("jid-1", validPayload());

        // Then the Gateway is pushed first, then the row is created
        InOrder order = inOrder(client, handler);
        ArgumentCaptor<Map<String, Object>> push = mapCaptor();
        order.verify(client).gatewayRequest(eq("jid-1"), eq("PUT"), eq("/api/v1/audit-log"), push.capture());
        order.verify(handler).create(eq(TABLE), any());
        assertThat(result.get("cluster_id")).isEqualTo("jid-1");
        assertThat(result.get("revision")).isEqualTo(1);
        assertThat((Map<String, Object>) result.get("body")).doesNotContainKey("service");
        Map<String, Object> pushBody = push.getValue();
        assertThat(pushBody.get("otel_endpoint")).isEqualTo("http://collector:4317");
        assertThat(pushBody.get("revision")).isEqualTo(1);
        assertThat(pushBody).containsKey("body");
        assertThat((Map<String, Object>) pushBody.get("body")).doesNotContainKey("service");
    }

    @Test
    void upsert_invalidProtocol_rejectedWithoutGatewayCall() {
        // Given an otel protocol outside grpc/http
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        AuditLogConfigService svc = new AuditLogConfigService(handler, client, fixedClock());
        Map<String, Object> payload = validPayload("otel", row("enabled", true, "endpoint", "http://x",
                "protocol", "udp"));

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", payload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("protocol");
        verifyNoInteractions(client);
        verify(handler, never()).create(anyString(), any());
    }

    @Test
    void upsert_payloadWithService_stripsServiceFromBody() {
        // Given a payload that carries the process-local "service" key
        Map<String, Object> body = AuditLogConfig.precheckAndBuildBody(validPayload("service", "gateway"));
        assertThat(body).doesNotContainKey("service");
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());
        when(handler.create(eq(TABLE), any())).thenReturn(storedRow(1, body));
        AuditLogConfigService svc = new AuditLogConfigService(handler, ackingClient(), fixedClock());

        // When
        svc.upsert("jid-1", validPayload("service", "gateway"));

        // Then
        ArgumentCaptor<Map<String, Object>> created = mapCaptor();
        verify(handler).create(eq(TABLE), created.capture());
        assertThat((Map<String, Object>) created.getValue().get("body")).doesNotContainKey("service");
    }

    @Test
    void upsert_existingRow_incrementsRevision() {
        // Given a stored row at revision 3
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(row("revision", 3)));
        when(handler.update(eq(TABLE), any(), any())).thenReturn(Optional.of(storedRow(4, Map.of())));
        AuditLogConfigService svc = new AuditLogConfigService(handler, client, fixedClock());

        // When
        Map<String, Object> result = svc.upsert("jid-1", validPayload());

        // Then
        assertThat(result.get("revision")).isEqualTo(4);
        ArgumentCaptor<Map<String, Object>> push = mapCaptor();
        verify(client).gatewayRequest(eq("jid-1"), eq("PUT"), eq("/api/v1/audit-log"), push.capture());
        assertThat(push.getValue().get("revision")).isEqualTo(4);
    }

    @Test
    void delete_existingRow_deletesGatewayBeforeDb() {
        // Given a stored row
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(row("id", 1)));
        when(handler.delete(eq(TABLE), any())).thenReturn(true);
        AuditLogConfigService svc = new AuditLogConfigService(handler, client, fixedClock());

        // When
        svc.delete("jid-1");

        // Then
        InOrder order = inOrder(client, handler);
        order.verify(client).gatewayRequest("jid-1", "DELETE", "/api/v1/audit-log", Map.of());
        order.verify(handler).delete(TABLE, Map.of("cluster_id", "jid-1"));
    }

    @Test
    void delete_missingRow_throwsNotFound() {
        // Given no stored row
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());
        AuditLogConfigService svc = new AuditLogConfigService(handler, mock(Client.class), fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.delete("jid-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");
    }

    @Test
    void pushSync_missingRow_skipsGateway() {
        // Given no stored row
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When
        Map<String, Object> ackResult = new AuditLogConfig(client).pushAuditLogConfigSyncToGateway(handler, "jid-1");

        // Then
        verifyNoInteractions(client);
        assertThat(((Map<?, ?>) ackResult.get("result")).get("synced")).isEqualTo(false);
    }

    @Test
    void pushSync_storedRow_putsRowToGateway() {
        // Given a stored row
        Map<String, Object> stored = row("schema_version", "1.0.0", "otel_enabled", true, "otel_endpoint",
                "http://x", "otel_protocol", "http", "data_center", "N", "system_code", "s", "node", null,
                "ntp_servers", List.of(), "ntp_sync_interval", "300s", "ntp_max_offset_ms", 500,
                "ntp_failover", true, "body", row("format", row("schema_version", "1.0.0")), "source", "manager",
                "revision", 2);
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(stored));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack());

        // When
        Map<String, Object> ackResult = new AuditLogConfig(client).pushAuditLogConfigSyncToGateway(handler, "jid-1");

        // Then
        assertThat(ackResult.get("success_flag")).isEqualTo(true);
        ArgumentCaptor<Map<String, Object>> push = mapCaptor();
        verify(client).gatewayRequest(eq("jid-1"), eq("PUT"), eq("/api/v1/audit-log"), push.capture());
        assertThat(push.getValue().get("revision")).isEqualTo(2);
        assertThat(push.getValue().get("otel_protocol")).isEqualTo("http");
    }

    @Test
    void upsert_sqliteRoundTrip_storesFlatColumnsAndFormatsTimestamps(@TempDir Path dir) {
        // Given a real SQLite database
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        AuditLogConfigService svc = new AuditLogConfigService(handler, ackingClient(), fixedClock());

        // When the config is created and then replaced
        svc.upsert("jid-1", validPayload());
        Map<String, Object> second = svc.upsert("jid-1", validPayload("node", "  "));

        // Then the flat columns, revision and UTC "Z" timestamps follow the Python row view
        assertThat(second.get("revision")).isEqualTo(2);
        assertThat(second.get("node")).isNull();
        assertThat(second.get("otel_enabled")).isEqualTo(true);
        assertThat(second.get("ntp_servers")).isEqualTo(List.of("ntp-a"));
        assertThat(second.get("ntp_max_offset_ms")).isEqualTo(500);
        assertThat(second.get("updated_at")).isEqualTo("2026-12-18T10:00:00.123456Z");
        assertThat(svc.get("jid-1")).isPresent();
        svc.delete("jid-1");
        assertThat(svc.get("jid-1")).isEmpty();
    }
}
