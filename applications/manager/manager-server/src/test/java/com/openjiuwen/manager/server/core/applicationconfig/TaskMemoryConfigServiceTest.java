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
 * Tests of manager_server/core/application_config/task_memory_config.py (no dedicated Python unit test exists; the
 * cases follow the module's merge rules and error messages).
 *
 * @since 2026-12-18
 */
class TaskMemoryConfigServiceTest {
    private static final String TABLE = "task_memory_config";

    @Test
    void validateAlgo_invalidValue_reportsSortedValidAlgos() {
        // Given / When / Then
        assertThat(TaskMemoryConfig.validateAlgo(null, "retrieval_algo")).isEmpty();
        assertThat(TaskMemoryConfig.validateAlgo("  ", "retrieval_algo")).isEmpty();
        assertThat(TaskMemoryConfig.validateAlgo(" ACE ", "retrieval_algo")).contains("ACE");
        assertThatThrownBy(() -> TaskMemoryConfig.validateAlgo("ace", "summary_algo"))
                .hasMessage("invalid summary_algo: 'ace' (valid: ['ACE', 'ReMe', 'ReasoningBank'])");
    }

    @Test
    void get_missingRow_throwsNotFound() {
        // Given no stored row
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When / Then
        assertThatThrownBy(() -> new TaskMemoryConfigService(handler, mock(Client.class), fixedClock())
                .get("jid-1"))
                .hasMessage("task_memory config not found");
    }

    @SuppressWarnings("unchecked")
    @Test
    void upsert_sqliteExistingRow_blankFieldsKeepStoredValues(@TempDir Path dir) {
        // Given a stored config
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        Client client = ackingClient();
        TaskMemoryConfigService svc = new TaskMemoryConfigService(handler, client, fixedClock());
        svc.upsert("jid-1", new TaskMemoryUpsertParams(true, " llm ", "emb", "key", "http://base", "ACE", null));

        // When only "enabled" changes
        Map<String, Object> data = svc.upsert("jid-1",
                new TaskMemoryUpsertParams(false, "", "", "", "", null, ""));

        // Then the push merges stored values and carries the formatted timestamp
        ArgumentCaptor<Map<String, Object>> push = ArgumentCaptor.forClass(Map.class);
        verify(client, times(2)).gatewayRequest(eq("jid-1"), eq("PUT"), eq("/api/v1/task-memory"), push.capture());
        assertThat(push.getAllValues().get(0)).isEqualTo(row("enabled", true, "llm_model", "llm",
                "embedding_model", "emb", "api_key", "key", "api_base", "http://base", "retrieval_algo", "ACE",
                "summary_algo", "", "updated_at", "2026-12-18T10:00:00.123456Z"));
        assertThat(push.getAllValues().get(1)).isEqualTo(row("enabled", false, "llm_model", "llm",
                "embedding_model", "emb", "api_key", "key", "api_base", "http://base", "retrieval_algo", "ACE",
                "summary_algo", "", "updated_at", "2026-12-18T10:00:00.123456Z"));
        assertThat(data.get("enabled")).isEqualTo(false);
        assertThat(data.get("llm_model")).isEqualTo("llm");
        assertThat(data.get("retrieval_algo")).isEqualTo("ACE");
        assertThat(data.get("summary_algo")).isEqualTo("");
    }

    @Test
    void pushSync_storedRow_mapsEmptyAlgosToNull() {
        // Given a stored row with empty algorithms
        DbHandler handler = mock(DbHandler.class);
        Client client = ackingClient();
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(row("enabled", 1, "llm_model", null,
                "embedding_model", "e", "api_key", "", "api_base", "b", "retrieval_algo", "", "summary_algo",
                "ReMe")));

        // When
        new TaskMemoryConfig(client).pushTaskMemoryConfigSyncToGateway(handler, "jid-1");

        // Then
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/task-memory", row("enabled", true, "llm_model", "",
                "embedding_model", "e", "api_key", "", "api_base", "b", "retrieval_algo", null, "summary_algo",
                "ReMe"));
    }

    @Test
    void upsert_invalidAlgo_rejectedBeforeGateway() {
        // Given
        Client client = mock(Client.class);
        DbHandler handler = mock(DbHandler.class);
        TaskMemoryConfigService svc = new TaskMemoryConfigService(handler, client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1",
                new TaskMemoryUpsertParams(true, "", "", "", "", "BM25", null)))
                .hasMessageStartingWith("invalid retrieval_algo: 'BM25'");
        verifyNoInteractions(client, handler);
    }
}
