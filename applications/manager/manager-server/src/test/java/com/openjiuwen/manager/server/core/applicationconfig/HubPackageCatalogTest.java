/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of tests/unit_tests/manager/test_package_allowlist_catalog.py. The patched {@code httpx.AsyncClient} is
 * replaced by a loopback HTTP server that serves the same Hub pages. The {@code verify} flag passed to httpx has no
 * observable equivalent here and is not asserted.
 *
 * @since 2026-12-18
 */
class HubPackageCatalogTest {
    private static final String HIDDEN = "794db1bfe8884d6897d62d3584894a59";

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private volatile boolean broken;
    private volatile String agentTemplatePage;

    @BeforeEach
    void startHub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/v1/plugins", this::handle);
        server.start();
    }

    @AfterEach
    void stopHub() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        calls.add(exchange.getRequestURI().getPath() + "?" + query);
        String body;
        int status = 200;
        if (broken) {
            status = 503;
            body = "{}";
        } else if (agentTemplatePage != null && query.startsWith("plugin_type=agent-template&page=1&")) {
            body = agentTemplatePage;
        } else if (query.startsWith("plugin_type=agent-template&page=1&")) {
            body = "{\"code\": 200, \"data\": {\"items\": ["
                    + "{\"asset_id\": \"asset-1\", \"plugin_type\": \"agent-template\", \"display_name\": \"Expert A\","
                    + " \"public_latest_version\": \"1.2.0\", \"short_desc\": \"Sales\","
                    + " \"download_url\": \"https://example.invalid/pkg\"},"
                    + "{\"asset_id\": \"" + HIDDEN + "\", \"plugin_type\": \"agent-template\","
                    + " \"display_name\": \"Hidden\", \"public_latest_version\": \"1.0.0\"},"
                    + "{\"asset_id\": \"not-this-kind\", \"plugin_type\": \"agent-group\","
                    + " \"display_name\": \"Wrong kind\"}"
                    + "], \"total\": 1, \"page\": 1, \"page_size\": 100}}";
        } else {
            body = "{\"code\": 200, \"data\": {\"items\": [], \"total\": 0, \"page\": 1, \"page_size\": 100}}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private HubPackageCatalog catalog() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        return new HubPackageCatalog(Settings.of(Map.of("TEAM_SKILLS_HUB_BASE_URL", base)), new ObjectMapper());
    }

    @Test
    void fetchPlatformPackageCatalog_hubPages_returnsVisibleRowsOfTheRightKind() {
        // Given the Hub serves one visible, one hidden and one wrong-kind item

        // When
        Map<String, Object> payload = catalog().fetchPlatformPackageCatalog();

        // Then each plugin type is queried once (total reached) and only the visible row remains
        assertThat(calls).containsExactly(
                "/api/v1/plugins?plugin_type=agent-template&page=1&page_size=100",
                "/api/v1/plugins?plugin_type=agent-group&page=1&page_size=100");
        assertThat(payload.get("error")).isEqualTo("");
        assertThat(payload.get("items")).isEqualTo(List.of(Map.of(
                "kind", "agent_template",
                "id", "asset-1",
                "display_name", "Expert A",
                "version", "1.2.0",
                "description", "Sales")));
    }

    @Test
    void fetchPlatformPackageCatalog_nonBmpIds_sortedByCodePointLikePython() {
        // Given two items of one kind whose ids UTF-16 order sorts the other way round
        agentTemplatePage = "{\"code\": 200, \"data\": {\"items\": ["
                + "{\"asset_id\": \"a-\uD83D\uDE00\", \"plugin_type\": \"agent-template\", \"display_name\": \"E\"},"
                + "{\"asset_id\": \"a-\uFF01\", \"plugin_type\": \"agent-template\", \"display_name\": \"F\"}"
                + "], \"total\": 2, \"page\": 1, \"page_size\": 100}}";

        // When
        Map<String, Object> payload = catalog().fetchPlatformPackageCatalog();

        // Then: Python sort key (kind, id) compares by code point ('\uff01' < '\U0001F600')
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).extracting(item -> item.get("id")).containsExactly("a-\uFF01", "a-\uD83D\uDE00");
    }

    @Test
    void fetchPlatformPackageCatalog_hubFailure_returnsEmptyItemsAndError() {
        // Given a failing Hub
        broken = true;

        // When
        Map<String, Object> payload = catalog().fetchPlatformPackageCatalog();

        // Then
        assertThat(payload.get("items")).isEqualTo(List.of());
        assertThat(payload.get("error")).isEqualTo("catalog unavailable");
    }

    @Test
    void fetchPlatformPackageCatalog_relativeBaseUrl_returnsUnavailable() {
        // Given a base URL without scheme
        HubPackageCatalog relative = new HubPackageCatalog(
                Settings.of(Map.of("TEAM_SKILLS_HUB_BASE_URL", "hub.example")), new ObjectMapper());

        // When
        Map<String, Object> payload = relative.fetchPlatformPackageCatalog();

        // Then
        assertThat(payload.get("error")).isEqualTo("catalog unavailable");
        assertThat(calls).isEmpty();
    }

    @Test
    void catalogRow_fallbacks_useNameThenId() {
        // Given / When / Then
        assertThat(HubPackageCatalog.catalogRow("agent_group", Map.of("asset_id", " g-1 ", "name", "Team")))
                .hasValueSatisfying(row -> {
                    assertThat(row.get("id")).isEqualTo("g-1");
                    assertThat(row.get("display_name")).isEqualTo("Team");
                    assertThat(row.get("version")).isEqualTo("");
                });
        assertThat(HubPackageCatalog.catalogRow("agent_group", Map.of("asset_id", "a/b"))).isEmpty();
        assertThat(HubPackageCatalog.catalogRow("agent_group", Map.of("asset_id", "x", "plugin_type", "AGENT_GROUP")))
                .isPresent();
    }
}
