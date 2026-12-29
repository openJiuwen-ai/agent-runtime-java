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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Port of tests/unit_tests/manager/test_user_preference_default.py (push the Gateway first, then write the mirror;
 * no DELETE) and of the {@code push_user_preference_default_sync_to_gateway} cases of
 * test_sync_data_to_gateway_app_configs.py.
 *
 * @since 2026-12-18
 */
class UserPreferenceDefaultServiceTest {
    private static final String TABLE = "user_preference_default";

    @Test
    void upsert_newRow_pushesGatewayThenCreatesRow() {
        // Given no mirror row
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());
        when(handler.create(eq(TABLE), any())).thenReturn(row("id", 1, "cluster_id", "jid-1",
                "preferred_language", "en", "extras", null, "created_at", null, "updated_at", null));
        UserPreferenceDefaultService svc = new UserPreferenceDefaultService(handler, client, fixedClock());

        // When
        Map<String, Object> data = svc.upsert("jid-1", "en");

        // Then extras are not pushed when they were not passed
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/user-preference-default",
                Map.of("preferred_language", "en"));
        verify(handler).create(eq(TABLE), any());
        assertThat(data.get("preferred_language")).isEqualTo("en");
        assertThat(data.get("cluster_id")).isEqualTo("jid-1");
    }

    @Test
    void upsert_invalidLanguage_rejectedBeforeGateway() {
        // Given
        Client client = mock(Client.class);
        UserPreferenceDefaultService svc =
                new UserPreferenceDefaultService(mock(DbHandler.class), client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", "fr"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("preferred_language");
        verifyNoInteractions(client);
    }

    @Test
    void upsert_gatewayFails_skipsDbWrite() {
        // Given a failing Gateway push
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("gw down"));
        UserPreferenceDefaultService svc = new UserPreferenceDefaultService(handler, client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", "zh"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("failed to sync to gateway: gw down");
        verify(handler, never()).create(anyString(), any());
        verify(handler, never()).update(anyString(), any(), any());
    }

    @Test
    void upsert_extrasWithPreferredLanguage_rejected() {
        // Given extras that try to carry the language
        Client client = mock(Client.class);
        UserPreferenceDefaultService svc =
                new UserPreferenceDefaultService(mock(DbHandler.class), client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", "zh", Map.of("preferred_language", "en")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("preferred_language must not be stored in extras");
        verifyNoInteractions(client);
    }

    @Test
    void upsert_sqliteExtrasUnsetThenNull_keepsThenClearsExtras(@TempDir Path dir) {
        // Given a stored mirror with extras
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        Client client = ackingClient();
        UserPreferenceDefaultService svc = new UserPreferenceDefaultService(handler, client, fixedClock());
        svc.upsert("jid-1", " ZH ", Map.of("ui", "compact"));

        // When extras are not passed, then passed as null
        Map<String, Object> kept = svc.upsert("jid-1", "en");
        Map<String, Object> cleared = svc.upsert("jid-1", "en", null);

        // Then
        assertThat(kept.get("preferred_language")).isEqualTo("en");
        assertThat(kept.get("extras")).isEqualTo(Map.of("ui", "compact"));
        assertThat(cleared.get("extras")).isNull();
        Map<String, Object> nullExtras = new LinkedHashMap<>();
        nullExtras.put("preferred_language", "en");
        nullExtras.put("extras", null);
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/user-preference-default", nullExtras);
        assertThat(cleared.get("updated_at")).isEqualTo("2026-12-18T10:00:00.123456Z");
    }

    @Test
    void pushSync_storedRow_putsLanguageAndExtras() {
        // Given a stored mirror with extras
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(
                Optional.of(row("preferred_language", "zh", "extras", row("ui", "compact"))));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack());

        // When
        Map<String, Object> result =
                new UserPreferenceDefault(client).pushUserPreferenceDefaultSyncToGateway(handler, "jid-1");

        // Then
        assertThat(result.get("success_flag")).isEqualTo(true);
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/user-preference-default",
                Map.of("preferred_language", "zh", "extras", Map.of("ui", "compact")));
    }

    @Test
    void pushSync_missingRow_skipsGateway() {
        // Given no mirror row
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When
        Map<String, Object> result =
                new UserPreferenceDefault(client).pushUserPreferenceDefaultSyncToGateway(handler, "jid-1");

        // Then
        verifyNoInteractions(client);
        assertThat(((Map<?, ?>) result.get("result")).get("synced")).isEqualTo(false);
    }
}
