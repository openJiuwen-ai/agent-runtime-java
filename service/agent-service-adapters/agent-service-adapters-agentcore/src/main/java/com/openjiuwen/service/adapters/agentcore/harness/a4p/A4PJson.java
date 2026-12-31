/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical JSON, base64url and Ed25519 helpers of the A4P protocol.
 *
 * <p>Canonical JSON follows Python {@code json.dumps(payload, ensure_ascii=False, sort_keys=True,
 * separators=(",", ":"), allow_nan=False)} so signatures made by either kernel verify in the other.</p>
 *
 * @since 2026-12-30
 */
public final class A4PJson {
    /** Environment variable of the intent server Ed25519 private key seed. */
    public static final String SIGNING_KEY_ENV = "INTENT_SERVER_ED25519_PRIVATE_KEY";

    /** Built-in development seed label, matching Python {@code INTENT_SERVER_PRIVATE_KEY_LABEL}. */
    public static final String DEFAULT_SIGNING_KEY_LABEL = "a4p-intent-server-ed25519-dev-v1";

    private static volatile SigningKey cachedKey;

    private A4PJson() {
    }

    /**
     * Returns the canonical JSON representation of a value.
     *
     * @param value maps, lists, strings, numbers, booleans or null
     * @return canonical JSON text
     */
    public static String canonical(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out);
        return out.toString();
    }

    private static void write(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean isFlag) {
            out.append(isFlag ? "true" : "false");
        } else if (value instanceof String text) {
            writeString(text, out);
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger) {
            out.append(value);
        } else if (value instanceof BigDecimal decimal) {
            out.append(decimal.toPlainString());
        } else if (value instanceof Double number) {
            writeFiniteNumber(number, out);
        } else if (value instanceof Float number) {
            writeFiniteNumber(number, out);
        } else if (value instanceof Map<?, ?> map) {
            writeMap(map, out);
        } else if (value instanceof Iterable<?> iterable) {
            writeIterable(iterable, out);
        } else {
            throw new A4PException("A4P_INVALID", "Unsupported JSON value type: " + value.getClass().getName());
        }
    }

    private static void writeFiniteNumber(Number number, StringBuilder out) {
        if (Double.isNaN(number.doubleValue()) || Double.isInfinite(number.doubleValue())) {
            throw new A4PException("A4P_INVALID", "Out of range float values are not JSON compliant");
        }
        out.append(number);
    }

    private static void writeMap(Map<?, ?> map, StringBuilder out) {
        TreeMap<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            sorted.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        out.append('{');
        boolean isFirst = true;
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            if (!isFirst) {
                out.append(',');
            }
            isFirst = false;
            writeString(entry.getKey(), out);
            out.append(':');
            write(entry.getValue(), out);
        }
        out.append('}');
    }

    private static void writeIterable(Iterable<?> iterable, StringBuilder out) {
        out.append('[');
        boolean isFirst = true;
        for (Object item : iterable) {
            if (!isFirst) {
                out.append(',');
            }
            isFirst = false;
            write(item, out);
        }
        out.append(']');
    }

    private static void writeString(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /**
     * Encodes bytes as unpadded base64url.
     *
     * @param bytes raw bytes
     * @return unpadded base64url text
     */
    public static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Decodes unpadded base64url text.
     *
     * @param text base64url text
     * @return raw bytes
     */
    public static byte[] base64UrlDecode(String text) {
        try {
            return Base64.getUrlDecoder().decode(text);
        } catch (IllegalArgumentException error) {
            throw new A4PException("A4P_AUTHORIZATION_INVALID", "invalid base64url value", error);
        }
    }

    /**
     * Encodes raw bytes as lowercase hex.
     *
     * @param bytes raw bytes
     * @return hex text
     */
    public static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    /**
     * Decodes lowercase or uppercase hex.
     *
     * @param text hex text
     * @return raw bytes
     */
    public static byte[] fromHex(String text) {
        try {
            return java.util.HexFormat.of().parseHex(text);
        } catch (IllegalArgumentException error) {
            throw new A4PException("A4P_AUTHORIZATION_INVALID", "invalid hex value", error);
        }
    }

    /**
     * Signs text with the intent server Ed25519 key.
     *
     * @param text text to sign
     * @return unpadded base64url signature
     */
    public static String signText(String text) {
        return signText(text, signingKey());
    }

    /**
     * Verifies a text signature with the intent server Ed25519 key.
     *
     * @param text signed text
     * @param signature unpadded base64url signature
     * @return whether the signature is valid
     */
    public static boolean verifyText(String text, String signature) {
        try {
            return verifyText(text, signature, signingKey());
        } catch (A4PException error) {
            return false;
        }
    }

    /**
     * Signs bytes with an explicit key.
     *
     * @param text text to sign
     * @param key signing key
     * @return unpadded base64url signature
     */
    public static String signText(String text, SigningKey key) {
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, new Ed25519PrivateKeyParameters(key.seed(), 0));
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        signer.update(data, 0, data.length);
        return base64Url(signer.generateSignature());
    }

    /**
     * Verifies a text signature with an explicit key.
     *
     * @param text signed text
     * @param signature unpadded base64url signature
     * @param key signing key
     * @return whether the signature is valid
     */
    public static boolean verifyText(String text, String signature, SigningKey key) {
        try {
            byte[] raw = base64UrlDecode(signature);
            Ed25519Signer signer = new Ed25519Signer();
            signer.init(false, new Ed25519PublicKeyParameters(key.publicKey(), 0));
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            signer.update(data, 0, data.length);
            return signer.verifySignature(raw);
        } catch (A4PException | IllegalArgumentException error) {
            return false;
        }
    }

    /**
     * Returns the intent server signing key derived from the environment or the built-in development seed.
     *
     * @return signing key
     */
    public static SigningKey signingKey() {
        SigningKey key = cachedKey;
        if (key != null) {
            return key;
        }
        synchronized (A4PJson.class) {
            key = cachedKey;
            if (key == null) {
                key = signingKeyFromEnv();
                cachedKey = key;
            }
            return key;
        }
    }

    /**
     * Derives a signing key from a raw 32-byte seed.
     *
     * @param seed 32-byte Ed25519 seed
     * @return signing key
     */
    public static SigningKey signingKeyFromSeed(byte[] seed) {
        if (seed == null || seed.length != 32) {
            throw new A4PException("SERVER_SIGNATURE_INVALID", "Ed25519 seed must be 32 bytes");
        }
        Ed25519PrivateKeyParameters privateKey = new Ed25519PrivateKeyParameters(seed, 0);
        return new SigningKey(seed.clone(), privateKey.generatePublicKey().getEncoded());
    }

    /**
     * Resets the cached signing key; intended for tests.
     */
    static void resetSigningKeyForTests() {
        cachedKey = null;
    }

    private static SigningKey signingKeyFromEnv() {
        String raw = System.getenv(SIGNING_KEY_ENV);
        if (raw == null || raw.isBlank()) {
            return signingKeyFromSeed(sha256(DEFAULT_SIGNING_KEY_LABEL.getBytes(StandardCharsets.UTF_8)));
        }
        String value = raw.strip();
        if ("-----BEGIN".equals(value.substring(0, Math.min(10, value.length())))) {
            return signingKeyFromPem(value);
        }
        byte[] seed;
        if (value.startsWith("hex:")) {
            seed = fromHex(value.substring(4));
        } else if (value.startsWith("base64:")) {
            seed = Base64.getDecoder().decode(value.substring(7));
        } else if (value.startsWith("base64url:")) {
            seed = base64UrlDecode(value.substring(10));
        } else {
            seed = base64UrlDecode(value);
        }
        if (seed.length != 32) {
            throw new A4PException("SERVER_SIGNATURE_INVALID",
                    SIGNING_KEY_ENV + " must decode to a 32-byte Ed25519 private key seed");
        }
        return signingKeyFromSeed(seed);
    }

    private static SigningKey signingKeyFromPem(String pem) {
        String body = pem.replaceAll("-----BEGIN [^-]+-----", "")
                .replaceAll("-----END [^-]+-----", "")
                .replaceAll("\\s+", "");
        byte[] der;
        try {
            der = Base64.getDecoder().decode(body);
        } catch (IllegalArgumentException error) {
            throw new A4PException("SERVER_SIGNATURE_INVALID", "invalid Ed25519 PEM private key", error);
        }
        try {
            org.bouncycastle.asn1.pkcs.PrivateKeyInfo info = org.bouncycastle.asn1.pkcs.PrivateKeyInfo
                    .getInstance(der);
            org.bouncycastle.asn1.ASN1OctetString inner = org.bouncycastle.asn1.ASN1OctetString
                    .getInstance(info.parsePrivateKey());
            return signingKeyFromSeed(inner.getOctets());
        } catch (A4PException | IllegalArgumentException | java.io.IOException error) {
            throw new A4PException("SERVER_SIGNATURE_INVALID", "invalid Ed25519 PEM private key", error);
        }
    }

    /**
     * Computes SHA-256.
     *
     * @param data input bytes
     * @return digest
     */
    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }

    /**
     * Deep copies a JSON-like value.
     *
     * @param value value to copy
     * @return deep copy
     */
    public static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }

    /**
     * Deep copies a map.
     *
     * @param map map to copy
     * @return deep copy
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> copyMap(Map<String, ?> map) {
        return map == null ? new LinkedHashMap<>() : (Map<String, Object>) deepCopy(map);
    }

    /**
     * Converts an arbitrary object to a string map with string keys.
     *
     * @param value candidate map
     * @return string map, empty when not a map
     */
    public static Map<String, Object> stringMap(Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    /**
     * Returns text of a value, empty for null.
     *
     * @param value candidate value
     * @return string text
     */
    public static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Two A4P JSON values are equal when their canonical forms are equal.
     *
     * @param left left value
     * @param right right value
     * @return whether they are equal
     */
    public static boolean jsonEquals(Object left, Object right) {
        try {
            return canonical(left).equals(canonical(right));
        } catch (A4PException | IllegalArgumentException error) {
            return false;
        }
    }

    /**
     * Intent server Ed25519 signing key.
     *
     * @param seed 32-byte private seed
     * @param publicKey 32-byte raw public key
     */
    public record SigningKey(byte[] seed, byte[] publicKey) {
        /**
         * Returns the public key as unpadded base64url.
         *
         * @return base64url public key
         */
        public String publicKeyBase64Url() {
            return base64Url(publicKey);
        }
    }
}
