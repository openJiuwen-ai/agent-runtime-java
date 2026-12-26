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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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

/**
 * Tests of manager_server/core/application_config/memory_config.py (no dedicated Python unit test exists; the cases
 * follow {@code _validate_memory_body}, the push body and the revision handling).
 *
 * @since 2026-12-18
 */
class MemoryConfigServiceTest {
    @Test
    void validateMemoryBody_invalidShapes_reportPythonMessages() {
        // Given / When / Then
        MemoryConfig.validateMemoryBody(row("engine", " Builtin ", "mode", "", "external", null));
        assertThatThrownBy(() -> MemoryConfig.validateMemoryBody("x")).hasMessage("body must be an object");
        assertThatThrownBy(() -> MemoryConfig.validateMemoryBody(row("engine", "redis")))
                .hasMessage("invalid memory.engine: 'redis'");
        assertThatThrownBy(() -> MemoryConfig.validateMemoryBody(row("mode", 3)))
                .hasMessage("invalid memory.mode: 3");
        assertThatThrownBy(() -> MemoryConfig.validateMemoryBody(row("external", "x")))
                .hasMessage("memory.external must be an object");
        assertThatThrownBy(() -> MemoryConfig.validateMemoryBody(row("forbidden_memory_definition", 1)))
                .hasMessage("memory.forbidden_memory_definition must be an object");
    }

    @Test
    void upsert_invalidBody_rejectedBeforeGateway() {
        // Given
        Client client = mock(Client.class);
        MemoryConfigService svc = new MemoryConfigService(mock(DbHandler.class), client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", row("engine", "redis")))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client);
    }

    @Test
    void upsert_sqliteCreateThenUpdate_wrapsBodyAndIncrementsRevision(@TempDir Path dir) {
        // Given a SQLite database
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        Client client = ackingClient();
        MemoryConfigService svc = new MemoryConfigService(handler, client, fixedClock());
        Map<String, Object> body = row("engine", "builtin", "external", row("url", "http://m"));

        // When
        svc.upsert("jid-1", row("engine", "none"));
        Map<String, Object> data = svc.upsert("jid-1", body);

        // Then
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/memory", row("body", body));
        assertThat(data.get("body")).isEqualTo(body);
        assertThat(data.get("revision")).isEqualTo(2);
        assertThat(data.get("source")).isEqualTo("manager");
    }

    @Test
    void pushSync_nullBody_pushesEmptyObject() {
        // Given a stored row without body
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq("memory_config"), any())).thenReturn(Optional.of(row("body", null)));

        // When
        new MemoryConfig(client).pushMemoryConfigSyncToGateway(handler, "jid-1");

        // Then
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/memory", row("body", Map.of()));
    }
}
