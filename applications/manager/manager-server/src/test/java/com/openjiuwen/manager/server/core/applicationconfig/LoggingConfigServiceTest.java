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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

/**
 * Port of the {@code push_logging_config_sync_to_gateway} cases of
 * tests/unit_tests/manager/test_sync_data_to_gateway_app_configs.py, plus the upsert merge logic of
 * manager_server/core/application_config/logging_config.py.
 *
 * @since 2026-12-18
 */
class LoggingConfigServiceTest {
    private static final String TABLE = "logging_config";

    @Test
    void pushSync_storedRow_putsManagerRow() {
        // Given a stored logging row
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(row("level", "WARNING", "console_level",
                "ERROR", "gateway", "INFO", "channel", null, "agent_server", "DEBUG", "full", null, "harness", null)));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack());

        // When
        Map<String, Object> result = new LoggingConfig(client).pushLoggingConfigSyncToGateway(handler, "jid-1");

        // Then
        assertThat(result.get("success_flag")).isEqualTo(true);
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/logging", row("level", "WARNING",
                "console_level", "ERROR", "gateway", "INFO", "channel", null, "agent_server", "DEBUG", "full", null,
                "harness", null));
    }

    @Test
    void pushSync_missingRow_skipsGateway() {
        // Given no stored row
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When
        Map<String, Object> result = new LoggingConfig(client).pushLoggingConfigSyncToGateway(handler, "jid-1");

        // Then
        verifyNoInteractions(client);
        assertThat(((Map<?, ?>) result.get("result")).get("synced")).isEqualTo(false);
    }

    @Test
    void pushSync_blankClusterId_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> new LoggingConfig(mock(Client.class))
                .pushLoggingConfigSyncToGateway(mock(DbHandler.class), "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cluster_id is required");
    }

    @Test
    void upsert_invalidLevel_reportsSortedValidLevels() {
        // Given
        Client client = mock(Client.class);
        LoggingConfigService svc = new LoggingConfigService(mock(DbHandler.class), client, fixedClock());

        // When / Then the message follows Python f"invalid {field}: {value!r} (valid: {sorted(...)})"
        assertThatThrownBy(() -> svc.upsert("jid-1", "INFO", null, "loud", null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid gateway: 'loud' (valid: ['CRITICAL', 'DEBUG', 'ERROR', 'INFO', 'NOTSET', "
                        + "'WARNING'])");
        verifyNoInteractions(client);
    }

    @SuppressWarnings("unchecked")
    @Test
    void upsert_sqliteExistingRow_keepsStoredComponentLevelsInPushAndDb(@TempDir Path dir) {
        // Given a stored row with component levels
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        Client client = ackingClient();
        LoggingConfigService svc = new LoggingConfigService(handler, client, fixedClock());
        svc.upsert("jid-1", "info", "error", "debug", null, null, null, null);

        // When only the root level changes
        Map<String, Object> data = svc.upsert("jid-1", " warning ", null, null, null, null, null, null);

        // Then the push and the stored row keep the earlier component levels
        ArgumentCaptor<Map<String, Object>> push = ArgumentCaptor.forClass(Map.class);
        verify(client, times(2))
                .gatewayRequest(eq("jid-1"), eq("PUT"), eq("/api/v1/logging"), push.capture());
        assertThat(push.getAllValues().get(1)).isEqualTo(row("level", "WARNING", "console_level", "ERROR",
                "gateway", "DEBUG", "channel", null, "agent_server", null, "full", null, "harness", null));
        assertThat(data.get("level")).isEqualTo("WARNING");
        assertThat(data.get("console_level")).isEqualTo("ERROR");
        assertThat(data.get("gateway")).isEqualTo("DEBUG");
        assertThat(data.get("channel")).isNull();
        assertThat(data.get("updated_at")).isEqualTo("2026-12-18T10:00:00.123456Z");
    }

    @Test
    void delete_missingRow_throwsNotFound() {
        // Given no stored row
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When / Then
        assertThatThrownBy(() -> new LoggingConfigService(handler, mock(Client.class), fixedClock())
                .delete("jid-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("logging config not found");
    }
}
