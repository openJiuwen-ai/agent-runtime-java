/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Boots the whole application in local mode (Python {@code tests/integration/test_http_smoke.py}: SQLite file,
 * in-process Redis, fake K8s, every background job) and checks the two smoke contracts of that suite that need no
 * configuration: {@code /healthz} and route without any scope.
 *
 * @since 2026-12-18
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"AGENT_RUNTIME_MODE=local", "OPENJIUWEN_SERVICE_HOST=127.0.0.1"})
class LocalModeApplicationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    @TempDir
    static Path tmp;

    @LocalServerPort
    private int port;

    @Autowired
    private OrchestratorSystemContext sysctx;

    @Autowired
    private LocalRedisServer localRedis;

    @DynamicPropertySource
    static void sqlitePath(DynamicPropertyRegistry registry) {
        registry.add("AGENT_RUNTIME_SQLITE_PATH", () -> tmp.resolve("smoke.db").toString());
    }

    @Test
    void healthz_localModeStarted_reportsInstanceId() throws IOException, InterruptedException {
        // Given the application started in local mode
        // When
        HttpResponse<String> response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/healthz")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        // Then
        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> body = JSON.readValue(response.body(), MAP_TYPE);
        assertThat(body).containsEntry("ok", true).containsEntry("instance_id", sysctx.instanceId())
            .containsEntry("service_type", "runtime");
        assertThat(localRedis.port()).isPositive();
    }

    @Test
    void route_noScopeConfigured_configNotFoundEnvelope() throws IOException, InterruptedException {
        // Given no config_sync has been sent
        String envelope = "{\"type\":\"route\",\"metadata\":{\"request_id\":\"req-smoke-1\",\"session_id\":\"sess-x\","
            + "\"user_id\":\"user\",\"bot_id\":\"bot\",\"extra\":{\"group_id\":\"grp\"}},\"rawdata\":{}}";
        // When
        HttpResponse<String> response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/route"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(envelope)).build(),
            HttpResponse.BodyHandlers.ofString());
        // Then 503 CONFIG_NOT_FOUND, not retryable (no retry_after), metadata echoed
        assertThat(response.statusCode()).isEqualTo(503);
        Map<String, Object> body = JSON.readValue(response.body(), MAP_TYPE);
        assertThat(body).containsEntry("type", "route").containsEntry("ok", false)
            .containsEntry("error_code", "CONFIG_NOT_FOUND")
            .containsEntry("error_message",
                "no routing scope matches (user_id='user', group_id='grp', bot_id='bot')")
            .containsEntry("rawdata", Map.of()).containsEntry("version", "1")
            .doesNotContainKey("retry_after");
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) body.get("metadata");
        assertThat(metadata).containsEntry("request_id", "req-smoke-1")
            .containsEntry("session_id", "sess-x").containsEntry("instance_id", null);
    }
}
