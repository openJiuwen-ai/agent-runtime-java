/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Port of manager_server/security/frame_signer.py.
 *
 * <p>Configuration push signing: attaches an Ed25519 signature to config.push frames. The signature covers
 * {@code revision}, {@code cluster_id}, {@code config} and the signature metadata
 * ({@code alg}/{@code key_id}/{@code ts}/{@code nonce}); after deterministic JSON canonicalisation it is
 * computed with the Manager's Ed25519 private key, and the Gateway verifies it with the Manager public key
 * distributed during the handshake.
 *
 * <p>The wire-protocol instance key is {@code cluster_id}.
 *
 * @since 2026-12-18
 */
public final class FrameSigner {
    /** Ed25519 algorithm name. */
    public static final String ALG_ED25519 = "Ed25519";

    private static final DateTimeFormatter ISO_MS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final SecureRandom RANDOM = new SecureRandom();

    private FrameSigner() {
    }

    /**
     * Deterministic JSON serialisation: sorted keys, no extra whitespace, non-ASCII preserved.
     *
     * @param obj JSON-compatible value
     * @return canonical JSON text
     */
    public static String canonicalJson(Object obj) {
        return PythonJson.dumps(obj, true, ",", ":");
    }

    /**
     * Builds the string to sign (signer and verifier must agree byte for byte).
     *
     * @param revision frame revision
     * @param clusterId instance key
     * @param config configuration body
     * @param alg signature algorithm
     * @param keyId public key version
     * @param ts timestamp
     * @param nonce nonce
     * @return canonical JSON signing string
     */
    public static String buildSigningString(Object revision, String clusterId, Object config, String alg,
            String keyId, String ts, String nonce) {
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("revision", revision);
        obj.put("cluster_id", clusterId);
        obj.put("config", config);
        obj.put("alg", alg);
        obj.put("key_id", keyId);
        obj.put("ts", ts);
        obj.put("nonce", nonce);
        return canonicalJson(obj);
    }

    private static String utcNowIsoMs(Clock clock) {
        return ISO_MS.format(clock.instant());
    }

    private static String payloadClusterId(Map<String, Object> payload) {
        Object value = payload.get("cluster_id");
        return isTruthy(value) ? PyStr.of(value) : "";
    }

    /**
     * Attaches a {@code sig} block to the payload of a config.push frame in place and returns the frame,
     * using the current time and a random nonce.
     *
     * @param frame frame with a {@code payload} object
     * @param signer signature provider
     * @param keyId public key version
     * @return the same frame
     */
    public static Map<String, Object> attachSignature(Map<String, Object> frame, SignatureProvider signer,
            String keyId) {
        return attachSignature(frame, signer, keyId, null, null, Clock.systemUTC());
    }

    /**
     * Attaches a {@code sig} block to the payload of a config.push frame in place and returns the frame.
     *
     * @param frame frame with a {@code payload} object
     * @param signer signature provider
     * @param keyId public key version; must not contain {@code ':'}
     * @param ts timestamp, or {@code null}/empty for the current UTC time with millisecond precision
     * @param nonce nonce, or {@code null}/empty for 16 random bytes in hex
     * @param clock clock used when {@code ts} is absent
     * @return the same frame
     * @throws IllegalArgumentException when {@code keyId} contains {@code ':'}
     * @throws NoSuchElementException when the frame lacks {@code payload}, {@code revision} or {@code config}
     *     (Python KeyError)
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> attachSignature(Map<String, Object> frame, SignatureProvider signer,
            String keyId, String ts, String nonce, Clock clock) {
        if (keyId.contains(":")) {
            throw new IllegalArgumentException("key_id must not contain ':'");
        }
        Map<String, Object> payload = (Map<String, Object>) require(frame, "payload");
        String stamp = ts == null || ts.isEmpty() ? utcNowIsoMs(clock) : ts;
        String once = nonce == null || nonce.isEmpty() ? tokenHex(16) : nonce;
        String clusterId = payloadClusterId(payload);
        String signing = buildSigningString(require(payload, "revision"), clusterId, require(payload, "config"),
                signer.alg(), keyId, stamp, once);
        Map<String, Object> sig = new LinkedHashMap<>();
        sig.put("alg", signer.alg());
        sig.put("key_id", keyId);
        sig.put("ts", stamp);
        sig.put("nonce", once);
        sig.put("value", CryptoPrimitives.b64e(signer.sign(signing.getBytes(StandardCharsets.UTF_8))));
        payload.put("sig", sig);
        return frame;
    }

    private static Object require(Map<String, Object> map, String key) {
        if (!map.containsKey(key)) {
            throw new NoSuchElementException(key);
        }
        return map.get(key);
    }

    private static String tokenHex(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        return true;
    }

    /** Python {@code str(value)} for the scalar values a cluster id can hold. */
    private static final class PyStr {
        private PyStr() {
        }

        static String of(Object value) {
            if (value instanceof Boolean) {
                return ((Boolean) value) ? "True" : "False";
            }
            if (value instanceof Double || value instanceof Float) {
                return PythonJson.floatRepr(((Number) value).doubleValue());
            }
            return String.valueOf(value);
        }
    }
}
