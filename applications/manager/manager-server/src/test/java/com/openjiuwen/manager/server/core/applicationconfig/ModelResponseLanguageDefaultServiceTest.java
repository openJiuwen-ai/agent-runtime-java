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
import static org.mockito.Mockito.never;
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
 * Port of tests/unit_tests/manager/test_model_response_language_default.py (push the Gateway first, then write the
 * mirror; no DELETE).
 *
 * @since 2026-12-18
 */
class ModelResponseLanguageDefaultServiceTest {
    private static final String TABLE = "model_response_language_default";
    private static final String PATH = "/api/v1/model-response-language-default";

    @Test
    void upsert_newRow_pushesGatewayThenCreatesRow() {
        // Given no mirror row
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());
        when(handler.create(eq(TABLE), any())).thenReturn(row("id", 1, "cluster_id", "jid-1",
                "model_response_language", "zh", "created_at", null, "updated_at", null));
        ModelResponseLanguageDefaultService svc =
                new ModelResponseLanguageDefaultService(handler, client, fixedClock());

        // When
        Map<String, Object> data = svc.upsert("jid-1", "zh");

        // Then
        verify(client).gatewayRequest("jid-1", "PUT", PATH, Map.of("model_response_language", "zh"));
        verify(handler).create(eq(TABLE), any());
        assertThat(data.get("model_response_language")).isEqualTo("zh");
    }

    @Test
    void upsert_invalidLanguage_rejectedBeforeGateway() {
        // Given
        Client client = mock(Client.class);
        ModelResponseLanguageDefaultService svc =
                new ModelResponseLanguageDefaultService(mock(DbHandler.class), client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", "fr"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model_response_language must be auto, zh or en");
        verifyNoInteractions(client);
    }

    @Test
    void upsert_gatewayFails_skipsDbWrite() {
        // Given a failing Gateway push
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("gw down"));
        ModelResponseLanguageDefaultService svc =
                new ModelResponseLanguageDefaultService(handler, client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", "auto"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("failed to sync to gateway");
        verify(handler, never()).create(anyString(), any());
        verify(handler, never()).update(anyString(), any(), any());
    }

    @Test
    void upsert_sqliteExistingRow_updatesNormalisedToken(@TempDir Path dir) {
        // Given a stored mirror
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        ModelResponseLanguageDefaultService svc =
                new ModelResponseLanguageDefaultService(handler, ackingClient(), fixedClock());
        svc.upsert("jid-1", "zh");

        // When the language is changed with mixed case and blanks
        Map<String, Object> data = svc.upsert("jid-1", " EN ");

        // Then
        assertThat(data.get("model_response_language")).isEqualTo("en");
        assertThat(svc.get("jid-1")).hasValueSatisfying(
                stored -> assertThat(stored.get("created_at")).isEqualTo("2026-12-18T10:00:00.123456Z"));
    }

    @Test
    void pushSync_storedRow_putsManagerRowToGateway() {
        // Given a stored mirror
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(row("model_response_language", "zh")));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack());

        // When
        Map<String, Object> result = new ModelResponseLanguageDefault(client)
                .pushModelResponseLanguageDefaultSyncToGateway(handler, "jid-1");

        // Then
        assertThat(result.get("success_flag")).isEqualTo(true);
        verify(handler).get(TABLE, Map.of("cluster_id", "jid-1"));
        verify(client).gatewayRequest("jid-1", "PUT", PATH, Map.of("model_response_language", "zh"));
    }

    @Test
    void pushSync_missingMirror_skipsGateway() {
        // Given no mirror
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When
        Map<String, Object> result = new ModelResponseLanguageDefault(client)
                .pushModelResponseLanguageDefaultSyncToGateway(handler, "jid-1");

        // Then
        verifyNoInteractions(client);
        assertThat(((Map<?, ?>) result.get("result")).get("synced")).isEqualTo(false);
    }
}
