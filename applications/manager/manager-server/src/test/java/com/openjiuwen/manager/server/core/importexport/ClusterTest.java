/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.sun.net.httpserver.HttpServer;

/**
 * Port of tests/unit_tests/manager/test_import_export_identity.py (identity base URL and identity request
 * cases) plus the pure helpers of manager_server/core/import_export/cluster.py that the Python round-trip tests
 * exercise (redaction, field-path flattening, leaf parsing, scalar coercion, sheet builders).
 *
 * <p>The identity center is a local {@link HttpServer}, the counterpart of the Python {@code httpx.MockTransport}.
 *
 * @since 2026-12-18
 */
class ClusterTest {
    private static final String IDENTITY_BASE = "http://identity.example:8770";
    private static final String FALLBACK_BASE = "http://legacy.example:8770";
    private static final String ORG_PATH = "/v1/orgs/org-1";

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ identity base URL

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        IDENTITY_BASE + "/v1/auth/public_key|" + FALLBACK_BASE + "|" + IDENTITY_BASE,
        "' " + IDENTITY_BASE + "/v1/auth/public_key/ '|" + FALLBACK_BASE + "|" + IDENTITY_BASE,
        IDENTITY_BASE + "/idp/v1/auth/public_key|" + FALLBACK_BASE + "|" + IDENTITY_BASE + "/idp",
        IDENTITY_BASE + "/custom-key|' " + FALLBACK_BASE + "/ '|" + FALLBACK_BASE,
        "''|" + FALLBACK_BASE + "|" + FALLBACK_BASE,
    })
    void identityBaseUrl_publicKeyAndFallback_matchesPython(String publicKeyUrl, String fallback, String expected) {
        // Given / When
        String base = Cluster.identityBaseUrl(publicKeyUrl, fallback);

        // Then
        assertThat(base).isEqualTo(expected);
    }

    // ------------------------------------------------------------------ identity request

    private Cluster clusterFor(String base) {
        Map<String, String> env = Map.of(
                "IDENTITY_PUBLIC_KEY_URL", base + "/v1/auth/public_key",
                "MANAGER_WEB_IDP_TARGET", FALLBACK_BASE);
        return new Cluster(new Settings(env::get));
    }

    private String startServer(int status, String body, AtomicReference<Map<String, String>> seen) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Map<String, String> request = new LinkedHashMap<>();
            request.put("method", exchange.getRequestMethod());
            request.put("uri", exchange.getRequestURI().toString());
            request.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            request.put("content_type", exchange.getRequestHeaders().getFirst("Content-Type"));
            request.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            seen.set(request);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void identityRequest_publicKeyBase_forwardsAuthorizationAndCompactJsonBody() throws IOException {
        // Given
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        String base = startServer(200, "{\"group_id\":\"org-1\"}", seen);
        Cluster cluster = clusterFor(base);

        // When
        Optional<Map<String, Object>> result =
                cluster.identityRequest("POST", ORG_PATH, "Bearer test", Map.of("group_id", "org-1"));

        // Then
        assertThat(result).contains(Map.of("group_id", "org-1"));
        assertThat(seen.get())
                .containsEntry("method", "POST")
                .containsEntry("uri", ORG_PATH)
                .containsEntry("authorization", "Bearer test")
                .containsEntry("content_type", "application/json")
                .containsEntry("body", "{\"group_id\":\"org-1\"}");
    }

    @Test
    void identityRequest_unreachableIdentityCenter_reportsUnavailable() throws IOException {
        // Given
        String base = startServer(200, "{}", new AtomicReference<>());
        server.stop(0);
        server = null;
        Cluster cluster = clusterFor(base);

        // When / Then
        assertThatThrownBy(() -> cluster.identityRequest("GET", ORG_PATH, "Bearer test"))
                .isInstanceOf(IdentityServiceUnavailableError.class)
                .hasMessageContaining("identity center is unavailable");
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 404})
    void identityRequest_okOrNotFound_returnsBodyOrEmpty(int status) throws IOException {
        // Given
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        Cluster cluster = clusterFor(startServer(status, "{\"group_id\":\"org-1\"}", seen));

        // When
        Optional<Map<String, Object>> result = cluster.identityRequest("GET", ORG_PATH, null);

        // Then
        assertThat(result.isPresent()).isEqualTo(status == 200);
        assertThat(seen.get().get("authorization")).isNull();
    }

    @Test
    void identityRequest_forbidden_raisesRequestFailedWithBody() throws IOException {
        // Given
        Cluster cluster = clusterFor(startServer(403, "{\"group_id\":\"org-1\"}", new AtomicReference<>()));

        // When / Then
        assertThatThrownBy(() -> cluster.identityRequest("GET", ORG_PATH, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("identity center request failed (403): {\"group_id\":\"org-1\"}");
    }

    @Test
    void identityRequest_nonObjectJson_returnsEmpty() throws IOException {
        // Given
        Cluster cluster = clusterFor(startServer(200, "[1, 2]", new AtomicReference<>()));

        // When / Then
        assertThat(cluster.identityRequest("GET", ORG_PATH, null)).isEmpty();
    }

    @Test
    void identityRequest_emptyBody_raisesJsonDecodeErrorText() throws IOException {
        // Given
        Cluster cluster = clusterFor(startServer(200, "", new AtomicReference<>()));

        // When / Then
        assertThatThrownBy(() -> cluster.identityRequest("POST", ORG_PATH + "/members", null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Expecting value: line 1 column 1 (char 0)");
        assertThat(Cluster.emptyJsonMessage(" \n  ")).isEqualTo("Expecting value: line 2 column 3 (char 4)");
    }

    // ------------------------------------------------------------------ redaction and leaves

    @Test
    void redact_sensitiveKeysAndEnvStyleValues_replacedWithPlaceholder() {
        // Given
        Map<String, Object> env1 = new LinkedHashMap<>();
        env1.put("name", "API_TOKEN");
        env1.put("value", "v");
        Map<String, Object> env2 = new LinkedHashMap<>();
        env2.put("name", "HOME");
        env2.put("value", "h");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("password", "");
        nested.put("Private-Key", "k");
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("api_key", "secret");
        value.put("env", List.of(env1, env2));
        value.put("nested", nested);
        value.put("plain", "ok");

        // When
        @SuppressWarnings("unchecked")
        Map<String, Object> redacted = (Map<String, Object>) Cluster.redact(value);

        // Then
        assertThat(redacted.get("api_key")).isEqualTo(Workbook.SENSITIVE_REDACTED);
        assertThat(redacted.get("plain")).isEqualTo("ok");
        assertThat(redacted.get("env")).isEqualTo(List.of(
                Map.of("name", "API_TOKEN", "value", Workbook.SENSITIVE_REDACTED),
                Map.of("name", "HOME", "value", "h")));
        assertThat(redacted.get("nested")).isEqualTo(
                Map.of("password", "", "Private-Key", Workbook.SENSITIVE_REDACTED));
    }

    @Test
    void flatten_nestedValues_producesStablePathsAndTypes() {
        // Given
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("b.c", 1);
        inner.put("", null);
        inner.put("list", List.of());
        inner.put("obj", Map.of());
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("a", inner);
        value.put("x", List.of(true, "s", 1.5));
        List<Cluster.Leaf> leaves = new ArrayList<>();

        // When
        Cluster.flatten(value, "data", leaves);

        // Then
        assertThat(leaves).containsExactly(
                new Cluster.Leaf("data.a[\"b.c\"]", "number", 1),
                new Cluster.Leaf("data.a[\"\"]", "null", null),
                new Cluster.Leaf("data.a.list", "array", ""),
                new Cluster.Leaf("data.a.obj", "object", ""),
                new Cluster.Leaf("data.x[0]", "boolean", true),
                new Cluster.Leaf("data.x[1]", "string", "s"),
                new Cluster.Leaf("data.x[2]", "number", 1.5));
    }

    @Test
    void setPath_flattenedLeaves_rebuildOriginalValue() {
        // Given
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("b.c", 1L);
        inner.put("list", new ArrayList<>());
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("a", inner);
        source.put("x", List.of(true, "s", 1.5));
        List<Cluster.Leaf> leaves = new ArrayList<>();
        Cluster.flatten(source, "", leaves);
        Map<String, Object> root = new LinkedHashMap<>();

        // When
        for (Cluster.Leaf leaf : leaves) {
            Cluster.setPath(root, leaf.path(), Cluster.parseLeaf(leaf.valueType(),
                    leaf.value() == null ? null : Cluster.pyStr(leaf.value())));
        }

        // Then
        assertThat(root.get("x")).isEqualTo(List.of(true, "s", 1.5));
        assertThat(((Map<?, ?>) root.get("a")).get("b.c")).isEqualTo(1);
        assertThat(((Map<?, ?>) root.get("a")).get("list")).isEqualTo(List.of());
    }

    @Test
    void pathTokens_malformedPath_rejected() {
        // Given / When / Then
        assertThat(Cluster.pathTokens("a[0][\"k\\\"q\"].b")).containsExactly("a", 0, "k\"q", "b");
        assertThatThrownBy(() -> Cluster.pathTokens("a..b"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid workbook field path: a..b");
        assertThatThrownBy(() -> Cluster.pathTokens("a[x]"))
                .hasMessage("invalid workbook field path: a[x]");
    }

    @Test
    void parseLeaf_valueTypes_followPythonRules() {
        // Given / When / Then
        assertThat(Cluster.parseLeaf("null", "x")).isNull();
        assertThat(Cluster.parseLeaf("Boolean", "Yes")).isEqualTo(true);
        assertThat(Cluster.parseLeaf("boolean", "0")).isEqualTo(false);
        assertThat(Cluster.parseLeaf("number", "3")).isEqualTo(3);
        assertThat(Cluster.parseLeaf("number", "2.5")).isEqualTo(2.5);
        assertThat(Cluster.parseLeaf("number", "1e3")).isEqualTo(1000.0);
        assertThat(Cluster.parseLeaf("number", null)).isEqualTo(0);
        assertThat(Cluster.parseLeaf("number", 9_007_199_254_740_991L)).isEqualTo(9_007_199_254_740_991L);
        assertThat(Cluster.parseLeaf("array", "ignored")).isEqualTo(List.of());
        assertThat(Cluster.parseLeaf("object", "ignored")).isEqualTo(Map.of());
        assertThat(Cluster.parseLeaf("", 5L)).isEqualTo("5");
        assertThat(Cluster.parseLeaf("string", null)).isEqualTo("");
        assertThatThrownBy(() -> Cluster.parseLeaf("number", "abc"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid literal for int() with base 10: 'abc'");
    }

    @Test
    void coerceScalar_columnTypes_followPythonRules() {
        // Given
        ColumnDefinition bool = ColumnDefinition.of("enabled", "boolean");
        ColumnDefinition integer = ColumnDefinition.of("count", "integer");
        ColumnDefinition real = ColumnDefinition.of("ratio", "float");
        ColumnDefinition text = ColumnDefinition.of("name", "string");

        // When / Then
        assertThat(Cluster.coerceScalar("", text)).isNull();
        assertThat(Cluster.coerceScalar(" TRUE ", bool)).isEqualTo(true);
        assertThat(Cluster.coerceScalar("no", bool)).isEqualTo(false);
        assertThat(Cluster.coerceScalar("42", integer)).isEqualTo(42);
        assertThat(Cluster.coerceScalar(3.0, integer)).isEqualTo(3);
        assertThat(Cluster.coerceScalar("1.5", real)).isEqualTo(1.5);
        assertThat(Cluster.coerceScalar(7L, text)).isEqualTo(7L);
        assertThatThrownBy(() -> Cluster.coerceScalar("x", integer))
                .hasMessage("invalid literal for int() with base 10: 'x'");
    }

    @Test
    void pyJsonDumps_containerArguments_useDefaultPythonSeparators() {
        // Given
        List<String> args = List.of("printf 'a'\nprintf 'b'", " trailer ", "\u4e2d");

        // When
        String json = Cluster.pyJsonDumps(args);

        // Then
        assertThat(json).isEqualTo("[\"printf 'a'\\nprintf 'b'\", \" trailer \", \"\u4e2d\"]");
        assertThat(ClusterPart2.containerArguments(json)).contains(args);
        assertThat(ClusterPart2.containerArguments("[1]")).isEmpty();
        assertThat(ClusterPart2.containerArguments("sh")).isEmpty();
    }

    @Test
    void referencedSubjectIds_grantsAndMatchExpr_splitUsersAndGroups() {
        // Given
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("instance_grant", List.of(
                Map.of("subject_type", "user", "subject_id", "u1"),
                Map.of("subject_type", "org", "subject_id", "g1")));
        rows.put("instance_agent_resource", List.of(
                Map.of("match_expr", List.of("user_id == \"u2\"", "group_id == \"__none__\""))));

        // When
        List<java.util.Set<String>> subjects = Cluster.referencedSubjectIds(rows);

        // Then
        assertThat(subjects.get(0)).containsExactlyInAnyOrder("u1", "u2");
        assertThat(subjects.get(1)).containsExactly("g1");
    }
}
