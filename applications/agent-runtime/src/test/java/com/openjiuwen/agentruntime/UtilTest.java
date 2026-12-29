/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Port of agent_runtime/tests/test_util.py (fingerprint determinism, defect 4 regression net) plus the remaining
 * pure helpers of util.py.
 *
 * <p>2026-08-26 field lesson: nested dict fields such as agent_env come back from a MySQL JSON column with
 * reordered keys; a key-order sensitive serialisation produced different deploy_ver values for the same template,
 * so warm pods were never reused. The fingerprint must be key-order independent for nested structures.
 *
 * @since 2026-12-18
 */
class UtilTest {
    @Test
    void keyUnsafe_braces_detected() {
        // Given / When / Then: '{' or '}' would cut the hash tag slot, either one is unsafe
        assertThat(Util.keyUnsafe("s{bad")).isTrue();
        assertThat(Util.keyUnsafe("s}bad")).isTrue();
        assertThat(Util.keyUnsafe("{scope}")).isTrue();
        assertThat(Util.keyUnsafe("")).isFalse();
        assertThat(Util.keyUnsafe("webhttp_24397e931841")).isFalse();
        assertThat(Util.keyUnsafe("scope-main:grp/bot")).isFalse();
        assertThat(Util.keyUnsafe(null)).isFalse();
    }

    @Test
    void fingerprint_nestedDictKeyOrder_insensitive() {
        // Given the payload order and the typical MySQL JSON normalised order
        Map<String, Object> payloadOrder = Fixtures.map("{'agent_env': {'AGENT_HTTP_ENABLED': 'true',"
            + " 'AGENT_HTTP_HOST': '0.0.0.0', 'AGENT_HTTP_PORT': '8080'}, 'agent_image': 'img:1', 'sse_port': 8080}");
        Map<String, Object> dbRoundtripOrder = Fixtures.map("{'sse_port': 8080, 'agent_image': 'img:1',"
            + " 'agent_env': {'AGENT_HTTP_HOST': '0.0.0.0', 'AGENT_HTTP_PORT': '8080', 'AGENT_HTTP_ENABLED': 'true'}}");
        // When / Then
        assertThat(Util.fingerprint(payloadOrder)).isEqualTo(Util.fingerprint(dbRoundtripOrder));
    }

    @Test
    void fingerprint_valueChange_detected() {
        // Given
        Map<String, Object> base = Fixtures.map("{'agent_image': 'img:1', 'agent_env': {'A': '1', 'B': '2'}}");
        // When / Then a scalar or nested value change changes the fingerprint (A-class sunset relies on it)
        assertThat(Util.fingerprint(base))
            .isNotEqualTo(Util.fingerprint(Fixtures.with(base, "agent_image", "img:2")));
        assertThat(Util.fingerprint(base)).isNotEqualTo(Util.fingerprint(
            Fixtures.map("{'agent_image': 'img:1', 'agent_env': {'A': '1', 'B': '3'}}")));
        assertThat(Util.fingerprint(base)).isNotEqualTo(Util.fingerprint(
            Fixtures.map("{'agent_image': 'img:1', 'agent_env': {'A': '1'}}")));
    }

    @Test
    void fingerprint_noneFields_filteredAndDeterministic() {
        // Given
        Map<String, Object> a = Fixtures.map("{'x': '1', 'n': null}");
        // When / Then
        assertThat(Util.fingerprint(a)).isEqualTo(Util.fingerprint(Fixtures.map("{'x': '1'}")));
        assertThat(Util.fingerprint(a)).isEqualTo(Util.fingerprint(Fixtures.map("{'n': null, 'x': '1'}")));
    }

    @Test
    void fingerprint_knownValues_matchPythonMd5OfCanonicalJson() {
        // Given values computed with Python:
        //   hashlib.md5(json.dumps(d, sort_keys=True, ensure_ascii=False, default=str).encode()).hexdigest()[:16]
        Map<String, Object> simple = new LinkedHashMap<>();
        simple.put("b", 1);
        simple.put("a", "x");
        // json.dumps -> '{"a": "x", "b": 1}'
        assertThat(Util.fingerprint(simple)).isEqualTo(md5Prefix("{\"a\": \"x\", \"b\": 1}"));
        Map<String, Object> mixed = Fixtures.map("{'f': 1.5, 't': true, 'l': [1, null, 'z'], 'u': '\u4e2d'}");
        assertThat(Util.fingerprint(mixed))
            .isEqualTo(md5Prefix("{\"f\": 1.5, \"l\": [1, null, \"z\"], \"t\": true, \"u\": \"\u4e2d\"}"));
    }

    private static String md5Prefix(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("MD5").digest(
                text.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException exc) {
            throw new IllegalStateException(exc);
        }
    }

    @Test
    void s_variousTypes_pythonStr() {
        assertThat(Util.s(null)).isEmpty();
        assertThat(Util.s("abc".getBytes(StandardCharsets.UTF_8))).isEqualTo("abc");
        assertThat(Util.s(new byte[] {(byte) 0xff})).isEqualTo("\ufffd");
        assertThat(Util.s(12)).isEqualTo("12");
        assertThat(Util.s(true)).isEqualTo("True");
    }

    @Test
    void toInt_badValues_default() {
        assertThat(Util.toInt("12")).isEqualTo(12);
        assertThat(Util.toInt(" 7 ")).isEqualTo(7);
        assertThat(Util.toInt("12".getBytes(StandardCharsets.UTF_8))).isEqualTo(12);
        assertThat(Util.toInt(null, 5)).isEqualTo(5);
        assertThat(Util.toInt("", 5)).isEqualTo(5);
        assertThat(Util.toInt("1.5", 5)).isEqualTo(5);
        assertThat(Util.toInt(true, 5)).isEqualTo(5);
    }

    @Test
    void nowTs_clock_secondsTruncated() {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_999L), ZoneOffset.UTC);
        assertThat(Util.nowTs(clock)).isEqualTo(1_700_000_000L);
        assertThat(Util.utcNow(clock)).isEqualTo(LocalDateTime.of(2023, 11, 14, 22, 13, 20, 999_000_000));
    }

    @Test
    void parseDatetime_wireValues_naiveUtc() {
        // Given / When / Then
        assertThat(Util.parseDatetime(null)).isEmpty();
        assertThat(Util.parseDatetime("")).isEmpty();
        assertThat(Util.parseDatetime("2026-01-02T03:04:05Z"))
            .contains(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        assertThat(Util.parseDatetime("2026-01-02T11:04:05+08:00"))
            .contains(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        assertThat(Util.parseDatetime("2026-01-02 03:04:05.123456"))
            .contains(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000));
        assertThat(Util.parseDatetime("2026-01-02")).contains(LocalDateTime.of(2026, 1, 2, 0, 0));
        LocalDateTime naive = LocalDateTime.of(2026, 1, 2, 3, 4);
        assertThat(Util.parseDatetime(naive)).contains(naive);
    }

    @Test
    void parseDatetime_invalid_valueErrorMessages() {
        assertThatThrownBy(() -> Util.parseDatetime("yesterday", "expires_at"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("expires_at must be an ISO-8601 datetime, got 'yesterday'");
        assertThatThrownBy(() -> Util.parseDatetime(5))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("datetime must be an ISO-8601 datetime or null, got 5");
    }
}
