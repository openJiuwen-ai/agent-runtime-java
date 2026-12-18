/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link FrameSigner} and its canonical JSON writer.
 *
 * <p>Port of manager_server/tests/test_frame_signer.py, plus byte-level comparisons with CPython
 * {@code json.dumps(..., sort_keys=True, separators=(",", ":"), ensure_ascii=False)} outputs.
 */
class FrameSignerTest {
    private static Map<String, Object> frame() {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("api_key", "sk");
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("op", "create");
        section.put("template", template);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("model_templates", section);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", "2026-06-01T10:00:00Z");
        payload.put("cluster_id", "gw-1");
        payload.put("config", config);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "config.push");
        frame.put("payload", payload);
        return frame;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Map<String, Object> frame) {
        return (Map<String, Object>) frame.get("payload");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sig(Map<String, Object> frame) {
        return (Map<String, Object>) payload(frame).get("sig");
    }

    private static boolean verify(Map<String, Object> frame, byte[] publicRaw) {
        Map<String, Object> payload = payload(frame);
        Map<String, Object> sig = sig(frame);
        String signing = FrameSigner.buildSigningString(payload.get("revision"), (String) payload.get("cluster_id"),
                payload.get("config"), (String) sig.get("alg"), (String) sig.get("key_id"), (String) sig.get("ts"),
                (String) sig.get("nonce"));
        return CryptoPrimitives.ed25519Verify(publicRaw, signing.getBytes(StandardCharsets.UTF_8),
                CryptoPrimitives.b64d((String) sig.get("value")));
    }

    @Test
    void canonicalJson_differentInsertionOrder_isDeterministic() {
        // Given the same object built in two key orders
        Map<String, Object> innerA = new LinkedHashMap<>();
        innerA.put("y", 2);
        innerA.put("x", 1);
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("b", 1);
        a.put("a", innerA);
        Map<String, Object> innerB = new LinkedHashMap<>();
        innerB.put("x", 1);
        innerB.put("y", 2);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("a", innerB);
        b.put("b", 1);

        // When / Then both canonicalise to the same compact sorted JSON
        assertThat(FrameSigner.canonicalJson(a)).isEqualTo(FrameSigner.canonicalJson(b))
                .isEqualTo("{\"a\":{\"x\":1,\"y\":2},\"b\":1}");
    }

    @Test
    void canonicalJson_unicodeControlCharsFloatsAndBigInts_matchPythonBytes() {
        // Given values that exercise escaping, code-point key order and float repr
        List<Object> numbers = new ArrayList<>(Arrays.asList(1, 2.5, -0.0, 1e16, 1e-05, 0.0001, 123456789.125, 0.1,
                1e22, true, null));
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("y", 2);
        inner.put("x", 1);
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("z", numbers);
        obj.put("\u00e4", "\u00e9\u2028\u0000\u001f\u007f\"\\/\n\t\b\f\r");
        obj.put("a", inner);
        obj.put("\uD83D\uDE00", "\uD83D\uDE00");
        obj.put("\uffff", 1);
        obj.put("B", new BigInteger("100000000000000000000"));

        // When canonicalising
        String json = FrameSigner.canonicalJson(obj);

        // Then the text equals CPython's output byte for byte
        String expected = "{\"B\":100000000000000000000,\"a\":{\"x\":1,\"y\":2},"
                + "\"z\":[1,2.5,-0.0,1e+16,1e-05,0.0001,123456789.125,0.1,1e+22,true,null],"
                + "\"\u00e4\":\"\u00e9\u2028\\u0000\\u001f\u007f\\\"\\\\/\\n\\t\\b\\f\\r\","
                + "\"\uffff\":1,\"\uD83D\uDE00\":\"\uD83D\uDE00\"}";
        assertThat(json.getBytes(StandardCharsets.UTF_8)).isEqualTo(expected.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void buildSigningString_fixedValues_matchesPythonSigningString() {
        // Given fixed signing inputs
        Map<String, Object> config = castMap(payload(frame()).get("config"));

        // When building the signing string
        String signing = FrameSigner.buildSigningString("2026-06-01T10:00:00Z", "gw-1", config, "Ed25519", "v1",
                "2026-06-01T10:00:00.000Z", "00112233445566778899aabbccddeeff");

        // Then it equals the Python canonical_json output
        assertThat(signing).isEqualTo("{\"alg\":\"Ed25519\",\"cluster_id\":\"gw-1\","
                + "\"config\":{\"model_templates\":{\"op\":\"create\",\"template\":{\"api_key\":\"sk\"}}},"
                + "\"key_id\":\"v1\",\"nonce\":\"00112233445566778899aabbccddeeff\","
                + "\"revision\":\"2026-06-01T10:00:00Z\",\"ts\":\"2026-06-01T10:00:00.000Z\"}");
    }

    @Test
    void attachSignature_freshFrame_addsSigFieldsAndAlg() {
        // Given a signer
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();

        // When attaching a signature
        Map<String, Object> frame = FrameSigner.attachSignature(frame(), new Ed25519Signer(pair.privateRaw(), "v1"),
                "v1");

        // Then the sig block carries alg, key_id, ts, nonce and value
        Map<String, Object> sig = sig(frame);
        assertThat(sig).containsOnlyKeys("alg", "key_id", "ts", "nonce", "value");
        assertThat(sig.get("alg")).isEqualTo(FrameSigner.ALG_ED25519);
        assertThat(sig.get("key_id")).isEqualTo("v1");
        assertThat((String) sig.get("ts")).isNotEmpty();
        assertThat((String) sig.get("nonce")).matches("[0-9a-f]{32}");
        assertThat((String) sig.get("value")).isNotEmpty();
        assertThat(payload(frame).get("cluster_id")).isEqualTo("gw-1");
    }

    @Test
    void attachSignature_fixedClock_usesIsoMillisecondsWithZ() {
        // Given a fixed clock with sub-millisecond precision
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T10:00:00.123456Z"), ZoneOffset.UTC);
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();

        // When attaching without explicit ts/nonce
        Map<String, Object> frame = FrameSigner.attachSignature(frame(), new Ed25519Signer(pair.privateRaw()), "v1",
                null, "", clock);

        // Then ts follows datetime.isoformat(timespec="milliseconds") with Z
        assertThat(sig(frame).get("ts")).isEqualTo("2026-06-01T10:00:00.123Z");
        assertThat(verify(frame, pair.publicRaw())).isTrue();
    }

    @Test
    void attachSignature_explicitTsAndNonce_signsExactPythonString() {
        // Given the RFC 8032 key (Ed25519 is deterministic) and fixed ts/nonce
        byte[] secret = java.util.HexFormat.of()
                .parseHex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");

        // When attaching the signature
        Map<String, Object> frame = FrameSigner.attachSignature(frame(), new Ed25519Signer(secret), "v1",
                "2026-06-01T10:00:00.000Z", "00112233445566778899aabbccddeeff", Clock.systemUTC());

        // Then the value is the signature over the Python canonical signing string
        String signing = "{\"alg\":\"Ed25519\",\"cluster_id\":\"gw-1\","
                + "\"config\":{\"model_templates\":{\"op\":\"create\",\"template\":{\"api_key\":\"sk\"}}},"
                + "\"key_id\":\"v1\",\"nonce\":\"00112233445566778899aabbccddeeff\","
                + "\"revision\":\"2026-06-01T10:00:00Z\",\"ts\":\"2026-06-01T10:00:00.000Z\"}";
        assertThat(sig(frame).get("value")).isEqualTo(CryptoPrimitives.b64e(
                CryptoPrimitives.ed25519Sign(secret, signing.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void attachSignature_roundtrip_verifies() {
        // Given a signed frame
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        Map<String, Object> frame = FrameSigner.attachSignature(frame(), new Ed25519Signer(pair.privateRaw(), "v1"),
                "v1");

        // When / Then it verifies with the public key
        assertThat(verify(frame, pair.publicRaw())).isTrue();
    }

    @Test
    void attachSignature_tamperedConfig_breaksSignature() {
        // Given a signed frame
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        Map<String, Object> frame = FrameSigner.attachSignature(frame(), new Ed25519Signer(pair.privateRaw(), "v1"),
                "v1");

        // When the config is tampered with
        Map<String, Object> config = castMap(payload(frame).get("config"));
        castMap(castMap(config.get("model_templates")).get("template")).put("api_key", "EVIL");

        // Then verification fails
        assertThat(verify(frame, pair.publicRaw())).isFalse();
    }

    @Test
    void attachSignature_wrongKey_fails() {
        // Given a frame signed with one key
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        CryptoPrimitives.RawKeyPair other = CryptoPrimitives.ed25519Generate();
        Map<String, Object> frame = FrameSigner.attachSignature(frame(), new Ed25519Signer(pair.privateRaw(), "v1"),
                "v1");

        // When / Then another public key does not verify it
        assertThat(verify(frame, other.publicRaw())).isFalse();
    }

    @Test
    void attachSignature_keyIdWithColon_raisesValueError() {
        // Given a signer
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();

        // When / Then a key id with ':' is rejected
        assertThatThrownBy(() -> FrameSigner.attachSignature(frame(), new Ed25519Signer(pair.privateRaw(), "v1"),
                "bad:id")).isInstanceOf(IllegalArgumentException.class).hasMessage("key_id must not contain ':'");
    }

    @Test
    void attachSignature_missingOrFalsyClusterId_signsEmptyString() {
        // Given a frame whose cluster_id is None
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        Map<String, Object> frame = frame();
        payload(frame).put("cluster_id", null);

        // When signing
        FrameSigner.attachSignature(frame, new Ed25519Signer(pair.privateRaw()), "v1", "t", "n", Clock.systemUTC());

        // Then str(payload.get("cluster_id") or "") == "" was signed
        String signing = FrameSigner.buildSigningString("2026-06-01T10:00:00Z", "",
                payload(frame).get("config"), "Ed25519", "v1", "t", "n");
        assertThat(CryptoPrimitives.ed25519Verify(pair.publicRaw(), signing.getBytes(StandardCharsets.UTF_8),
                CryptoPrimitives.b64d((String) sig(frame).get("value")))).isTrue();
    }

    @Test
    void attachSignature_pythonGeneratedVector_producesIdenticalSignature() {
        // Given the frame, key, ts and nonce that CPython's attach_signature signed (RFC 8032 test 1 secret)
        byte[] secret = HexFormat.of().parseHex("9d61b19deffd5a60ba844af492ec2c4cc44449c5697b326919703bac031cae7f");
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("t", 0.7);
        parameters.put("n", List.of(1, 2));
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("api_key", "sk-\u5bc6");
        template.put("parameters", parameters);
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("op", "create");
        section.put("template", template);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", "r-7");
        payload.put("cluster_id", "gw-\u4e2d");
        payload.put("config", Map.of("model_templates", section));
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "config.push");
        frame.put("payload", payload);

        // When signing with the same inputs
        FrameSigner.attachSignature(frame, new Ed25519Signer(secret, "v3"), "v3", "2026-12-18T01:02:03.456Z",
                "ab".repeat(16), Clock.systemUTC());

        // Then the base64 signature equals the one Python produced byte for byte
        assertThat(sig(frame).get("value")).isEqualTo("UCu6ShQbyilclJesjVN+vuEJybuNK6ZcJEv69TSNHvN92XevVaXg3oWpLW+"
                + "atj4PCTm4soIfkz3HxbR18EA+Dw==");
    }

    @Test
    void canonicalJson_numericKeys_sortNumericallyLikePython() {
        // Given a dict with int keys (Python sorts the original keys, not their text)
        Map<Object, Object> obj = new LinkedHashMap<>();
        obj.put(10, 1);
        obj.put(9, 2);
        obj.put(100L, 3);

        // When / Then the output matches CPython's {"9":2,"10":1,"100":3}
        assertThat(FrameSigner.canonicalJson(obj)).isEqualTo("{\"9\":2,\"10\":1,\"100\":3}");
    }

    @Test
    void canonicalJson_mixedKeyTypes_raisesTypeError() {
        // Given a dict mixing str and int keys
        Map<Object, Object> obj = new LinkedHashMap<>();
        obj.put("a", 1);
        obj.put(1, 2);

        // When / Then sorting fails like Python's TypeError
        assertThatThrownBy(() -> FrameSigner.canonicalJson(obj)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'<' not supported");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }
}
