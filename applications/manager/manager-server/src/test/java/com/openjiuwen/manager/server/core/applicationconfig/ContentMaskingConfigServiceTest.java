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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

/**
 * Tests of manager_server/core/application_config/content_masking_config.py (no dedicated Python unit test exists;
 * the cases follow the module's validation rules and the push-then-write order).
 *
 * @since 2026-12-18
 */
class ContentMaskingConfigServiceTest {
    @Test
    void normalizeRules_validRules_stripsTitleAndPattern() {
        // Given / When
        List<Map<String, String>> cleaned = ContentMaskingConfig.normalizeRules(
                List.of(row("title", " Phone ", "pattern", " \\d{11} ")));

        // Then
        assertThat(cleaned).containsExactly(Map.of("title", "Phone", "pattern", "\\d{11}"));
    }

    @Test
    void normalizeRules_jsonString_parsedAsArray() {
        // Given / When / Then
        assertThat(ContentMaskingConfig.normalizeRules("[{\"title\": \"a\", \"pattern\": \"b\"}]"))
                .containsExactly(Map.of("title", "a", "pattern", "b"));
        assertThat(ContentMaskingConfig.normalizeRules(null)).isEmpty();
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules("{oops"))
                .hasMessage("rules must be a JSON array");
        // json.loads rejects trailing data ("Extra data")
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules("[] []"))
                .hasMessage("rules must be a JSON array");
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(Map.of()))
                .hasMessage("rules must be an array");
    }

    @Test
    void normalizeRules_pythonNamedGroup_accepted() {
        // Given a pattern valid for Python re but not for raw java.util.regex
        List<Object> rules = List.of(row("title", "id", "pattern", "(?P<id>\\d+)-(?P=id)"));

        // When / Then
        assertThat(ContentMaskingConfig.normalizeRules(rules)).hasSize(1);
    }

    @Test
    void normalizeRules_invalidRules_reportPythonMessages() {
        // Given / When / Then
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(List.of("x")))
                .hasMessage("rule[0] must be an object");
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(List.of(row("pattern", "a"))))
                .hasMessage("rule[0].title is required");
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(List.of(row("title", "t".repeat(65),
                "pattern", "a"))))
                .hasMessage("rule[0].title exceeds 64 characters");
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(List.of(row("title", "t", "pattern", " "))))
                .hasMessage("rule[0].pattern is required");
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(List.of(row("title", "t", "pattern",
                "p".repeat(257)))))
                .hasMessage("rule[0].pattern exceeds 256 characters");
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(List.of(row("title", "t", "pattern", "("))))
                .hasMessageStartingWith("rule[0].pattern is invalid: ");
        List<Object> tooMany = new ArrayList<>();
        for (int i = 0; i < 33; i++) {
            tooMany.add(row("title", "t", "pattern", "a"));
        }
        assertThatThrownBy(() -> ContentMaskingConfig.normalizeRules(tooMany))
                .hasMessage("at most 32 rules are allowed");
    }

    @Test
    void upsert_invalidRules_rejectedWithoutGatewayCall() {
        // Given
        Client client = mock(Client.class);
        ContentMaskingConfigService svc =
                new ContentMaskingConfigService(mock(DbHandler.class), client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", true, List.of(row("title", "", "pattern", "a"))))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client);
    }

    @Test
    void upsert_gatewayFails_skipsDbWrite() {
        // Given a failing Gateway push
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("gw down"));
        ContentMaskingConfigService svc = new ContentMaskingConfigService(handler, client, fixedClock());

        // When / Then
        assertThatThrownBy(() -> svc.upsert("jid-1", true, List.of()))
                .hasMessage("failed to sync to gateway: gw down");
        verifyNoInteractions(handler);
    }

    @Test
    void upsert_sqliteCreateThenUpdate_incrementsRevisionAndPushesFirst(@TempDir Path dir) {
        // Given a SQLite database
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        Client client = ackingClient();
        ContentMaskingConfigService svc = new ContentMaskingConfigService(handler, client, fixedClock());

        // When
        svc.upsert("jid-1", false, List.of());
        Map<String, Object> data = svc.upsert("jid-1", true, List.of(row("title", "Phone", "pattern", "\\d+")));

        // Then
        InOrder order = inOrder(client);
        order.verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/content-masking",
                row("enabled", false, "rules", List.of()));
        order.verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/content-masking",
                row("enabled", true, "rules", List.of(Map.of("title", "Phone", "pattern", "\\d+"))));
        assertThat(data.get("enabled")).isEqualTo(true);
        assertThat(data.get("rules")).isEqualTo(List.of(Map.of("title", "Phone", "pattern", "\\d+")));
        assertThat(data.get("revision")).isEqualTo(2);
        assertThat(data.get("source")).isEqualTo("manager");
        assertThat(data.get("created_at")).isEqualTo("2026-12-18T10:00:00.123456Z");
        svc.delete("jid-1");
        assertThatThrownBy(() -> svc.delete("jid-1")).hasMessage("content masking config not found");
    }
}
