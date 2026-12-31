/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of the A4P canonical JSON, signing, mandate, token and scope building blocks.
 *
 * @since 2026-12-30
 */
class A4PProtocolTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T08:00:00Z"), ZoneOffset.UTC);

    @Test
    void canonicalJsonAndSignature_matchPythonGoldenVector() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("b", "中文");
        payload.put("a", 1);
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("z", true);
        nested.put("a", null);
        payload.put("nested", nested);
        payload.put("arr", List.of(1, "x"));

        String canonical = A4PJson.canonical(payload);
        assertThat(canonical).isEqualTo("{\"a\":1,\"arr\":[1,\"x\"],\"b\":\"中文\",\"nested\":{\"a\":null,\"z\":true}}");
        A4PJson.SigningKey key = A4PJson.signingKeyFromSeed(
                A4PJson.sha256(A4PJson.DEFAULT_SIGNING_KEY_LABEL.getBytes(StandardCharsets.UTF_8)));
        assertThat(key.publicKeyBase64Url()).isEqualTo("4UdfcIBWwB7yBC5yVYPbaQG8L5nbMP5C4kWhK0ge99w");
        String signature = A4PJson.signText(canonical, key);
        assertThat(signature).isEqualTo(
                "boENQzXtqrUs7_DCyZoANpv-O-N2LBLQvjxjZg6-pNHrv_4dvmDW6cTQgKBvc825E4y7qvNMTgAv0WKjey3lBg");
        assertThat(A4PJson.verifyText(canonical, signature, key)).isTrue();
        assertThat(A4PJson.verifyText(canonical + " ", signature, key)).isFalse();
    }

    @Test
    void intentScope_matching_appliesWildcardsExtraParamsAndMissingParams() {
        Map<String, Object> scope = Map.of("actions", List.of(
                Map.of("name", "bash", "params", Map.of("command", "echo *"), "allowExtraParams", false),
                Map.of("name", "read_file", "params", Map.of("file_path", "/tmp/a/*.txt"),
                        "allowExtraParams", true)));
        assertThat(A4PScope.paramsMatchIntentScope(scope, "bash", Map.of("command", "echo hi")).isValid()).isTrue();
        assertThat(A4PScope.paramsMatchIntentScope(scope, "bash",
                Map.of("command", "echo hi", "timeout", 5)).isValid()).isFalse();
        assertThat(A4PScope.paramsMatchIntentScope(scope, "bash", Map.of("command", "ls")).isValid()).isFalse();
        assertThat(A4PScope.paramsMatchIntentScope(scope, "read_file",
                Map.of("file_path", "/tmp/a/b.txt", "limit", 10)).isValid()).isTrue();
        assertThat(A4PScope.paramsMatchIntentScope(scope, "write_file",
                Map.of("file_path", "/tmp/a/b.txt")).isValid()).isFalse();
    }

    @Test
    void intentMandateAndToken_roundTripAndRejectMismatches() {
        List<Map<String, Object>> actions = List.of(
                Map.of("name", "bash", "params", Map.of("command", "echo hi"), "allowExtraParams", true));
        A4PIntentMandate.CreateSpec spec = new A4PIntentMandate.CreateSpec("local://test", "agent", actions,
                null, 3600, null, false, null, null);
        Map<String, Object> mandate = A4PIntentMandate.create(spec, CLOCK);
        assertThat(mandate.get("type")).isEqualTo("a4p/v1/intent-mandate");
        assertThat(A4PIntentMandate.verify(mandate, "local://test", null, false, CLOCK).isValid()).isTrue();
        assertThat(A4PIntentMandate.verify(mandate, "local://other", null, false, CLOCK).isValid()).isFalse();

        Map<String, Object> approved = A4PIntentMandate.approveUserMandate(mandate);
        assertThat(A4PIntentMandate.matchesPending(approved, mandate)).isTrue();
        Map<String, Object> token = A4PIntentToken.issue(approved, "jiuwenswarm-local-user", CLOCK);
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("action", "bash");
        expected.put("params", Map.of("command", "echo hi"));
        expected.put("agentId", "agent:agent");
        expected.put("userId", "jiuwenswarm-local-user");
        A4PIntentToken.Verification ok = A4PIntentToken.verify(token, expected, A4PIntentTokenUsageStore.IN_MEMORY,
                CLOCK);
        assertThat(ok.isValid()).isTrue();
        assertThat(ok.matchedScope().get("action")).isEqualTo("bash");

        Map<String, Object> wrongParams = new LinkedHashMap<>(expected);
        wrongParams.put("params", Map.of("command", "rm -rf /"));
        assertThat(A4PIntentToken.verify(token, wrongParams, A4PIntentTokenUsageStore.IN_MEMORY, CLOCK).isValid())
                .isFalse();

        Clock expired = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        A4PIntentToken.Verification late = A4PIntentToken.verify(token, expected,
                A4PIntentTokenUsageStore.IN_MEMORY, expired);
        assertThat(late.isValid()).isFalse();
        assertThat(late.code()).isEqualTo("TOKEN_EXPIRED");
    }

    @Test
    void intentToken_executionPolicy_limitsExecutions() {
        Map<String, Object> policy = Map.of("maxExecutions", 1);
        List<Map<String, Object>> actions = List.of(
                Map.of("name", "bash", "params", Map.of("command", "echo hi"), "allowExtraParams", true));
        A4PIntentMandate.CreateSpec spec = new A4PIntentMandate.CreateSpec("local://test", "agent", actions,
                policy, 3600, null, false, null, null);
        Map<String, Object> mandate = A4PIntentMandate.create(spec, CLOCK);
        Map<String, Object> token = A4PIntentToken.issue(A4PIntentMandate.approveUserMandate(mandate),
                "jiuwenswarm-local-user", CLOCK);
        A4PIntentTokenUsageStore store = new A4PIntentTokenUsageStore.SqliteStore(
                Path.of("target", "a4p-usage-test", "usage.sqlite3"), CLOCK);
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("action", "bash");
        expected.put("params", Map.of("command", "echo hi"));
        expected.put("agentId", "agent:agent");
        expected.put("userId", "jiuwenswarm-local-user");
        assertThat(A4PIntentToken.verify(token, expected, store, CLOCK).isValid()).isTrue();
        A4PIntentToken.Verification second = A4PIntentToken.verify(token, expected, store, CLOCK);
        assertThat(second.isValid()).isFalse();
        assertThat(second.code()).isEqualTo("TOKEN_USAGE_EXCEEDED");
    }

    @Test
    void cronIntentTokenStore_persistsAndPrunesExpired(@TempDir Path directory) {
        Path db = directory.resolve("a4p").resolve(A4PCronIntentTokenStore.DB_FILENAME);
        A4PCronIntentTokenStore store = new A4PCronIntentTokenStore(db, CLOCK);
        Map<String, Object> token = Map.of(
                "type", "a4p/v1/intent-token",
                "tokenId", "tok-1",
                "intent", Map.of("actions", List.of(
                        Map.of("name", "bash", "params", Map.of("command", "pwd"), "allowExtraParams", true))),
                "expireAt", "2026-12-31T08:00:00Z");
        store.put("job-1", token);
        assertThat(store.get("job-1")).containsEntry("tokenId", "tok-1");
        assertThat(store.get("missing")).isEmpty();
        Map<String, Object> summary = A4PCronIntentTokenStore.summary("job-1", store.get("job-1"));
        assertThat(summary).containsEntry("cronJobId", "job-1").containsEntry("tokenId", "tok-1");

        A4PCronIntentTokenStore later = new A4PCronIntentTokenStore(db,
                Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC));
        assertThat(later.get("job-1")).isEmpty();
        assertThat(later.pruneExpired()).isEqualTo(0);
    }
}
