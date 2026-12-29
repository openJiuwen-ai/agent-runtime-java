/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/security/field_crypto.py.
 *
 * <p>Field-level encryption for configuration push (envelope encryption). Every frame generates a
 * one-time data key (DEK); registered sensitive fields are encrypted with AES-256-GCM into the envelope
 * {@code ENC:v1:dek:<wrap>:<base64>}. The DEK itself is wrapped with the Gateway's X25519 encryption
 * public key and shipped with the {@code enc} metadata. Non-sensitive metadata such as {@code op} and
 * {@code template_id} stays in plaintext.
 *
 * @since 2026-12-18
 */
public final class FieldCrypto {
    /** Envelope prefix of an encrypted field value. */
    public static final String ENC_PREFIX = "ENC:v1:";

    /** Envelope version. */
    public static final String ENC_VERSION = "v1";

    /** Encryption scheme name. */
    public static final String ENC_SCHEME = "hybrid";

    /** DEK algorithm description. */
    public static final String DEK_ALG = "X25519-HKDF-SHA256+AES-256-GCM";

    /**
     * Section name -> sensitive field paths (supports {@code a.b} nesting and the {@code a[].b} array
     * wildcard).
     */
    public static final Map<String, List<String>> SENSITIVE_FIELDS = sensitiveFields();

    private static final SecureRandom RANDOM = new SecureRandom();

    private FieldCrypto() {
    }

    /**
     * Result of {@link #encryptSensitiveFields(String, Map, byte[])}: (ciphertext body, encrypted field paths).
     *
     * @param body the body with the sensitive fields replaced by envelopes
     * @param encrypted encrypted field paths, each prefixed with {@code <section>.}
     */
    public record EncryptedBody(Map<String, Object> body, List<String> encrypted) {
    }

    /**
     * Result of {@link #wrapDekForGateway(byte[], byte[])}: (epk_b64, wrapped_dek_b64).
     *
     * @param epkB64 base64 of the ephemeral X25519 public key
     * @param wrappedDekB64 base64 of {@code nonce | ct}
     */
    public record WrappedDek(String epkB64, String wrappedDekB64) {
    }

    /** One addressable leaf: {@code (holder_dict, key)}. */
    private record Leaf(Map<String, Object> holder, String key) {
    }

    private static Map<String, List<String>> sensitiveFields() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        out.put("model_templates", List.of("template.api_key", "template.parameters"));
        out.put("embedding_templates", List.of("template.api_key", "templates[].api_key", "updates.api_key"));
        out.put("service_config_templates", List.of("template.kubeconfig"));
        out.put("extension_config_templates", List.of("template.hook_config", "template.custom_config"));
        out.put("skill_prebuilt_templates", List.of("template.package_url"));
        return Collections.unmodifiableMap(out);
    }

    /**
     * Whether a value is already an encryption envelope.
     *
     * @param value any value
     * @return {@code true} for strings starting with {@link #ENC_PREFIX}
     */
    public static boolean isEncrypted(Object value) {
        return value instanceof String && ((String) value).startsWith(ENC_PREFIX);
    }

    /**
     * Generates a one-time data key (AES-256).
     *
     * @return 32 random bytes
     */
    public static byte[] newDek() {
        byte[] dek = new byte[32];
        RANDOM.nextBytes(dek);
        return dek;
    }

    /**
     * Resolves a field path and returns the addressable leaves as {@code (holder_dict, key)} pairs.
     */
    @SuppressWarnings("unchecked")
    private static List<Leaf> walk(Object node, List<String> parts) {
        if (parts.isEmpty() || !(node instanceof Map)) {
            return List.of();
        }
        Map<String, Object> dict = (Map<String, Object>) node;
        String head = parts.get(0);
        List<String> rest = parts.subList(1, parts.size());
        if (head.endsWith("[]")) {
            String key = head.substring(0, head.length() - 2);
            Object arr = dict.get(key);
            List<Leaf> out = new ArrayList<>();
            if (arr instanceof List) {
                for (Object item : (List<Object>) arr) {
                    if (!rest.isEmpty() && item instanceof Map) {
                        out.addAll(walk(item, rest));
                    }
                }
            }
            return out;
        }
        if (rest.isEmpty()) {
            return dict.containsKey(head) ? List.of(new Leaf(dict, head)) : List.of();
        }
        Object child = dict.get(head);
        return child instanceof Map ? walk(child, rest) : List.of();
    }

    private static List<String> split(String path) {
        return Arrays.asList(path.split("\\.", -1));
    }

    /**
     * Whether the body contains a registered sensitive field that is not yet encrypted.
     *
     * @param section section name
     * @param body section body
     * @return {@code true} when at least one registered field holds a non-null plaintext value
     */
    public static boolean hasSensitive(String section, Map<String, Object> body) {
        for (String path : SENSITIVE_FIELDS.getOrDefault(section, List.of())) {
            for (Leaf leaf : walk(body, split(path))) {
                Object value = leaf.holder().get(leaf.key());
                if (value != null && !isEncrypted(value)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Encrypts the registered sensitive fields of a section body with this frame's DEK.
     *
     * <p>The input is never modified: the body is deep-copied first. When the section has no registered
     * fields the original body object is returned unchanged with an empty path list.
     *
     * @param section section name
     * @param body section body
     * @param dek this frame's data key
     * @return (ciphertext body, encrypted field paths)
     */
    public static EncryptedBody encryptSensitiveFields(String section, Map<String, Object> body, byte[] dek) {
        List<String> paths = SENSITIVE_FIELDS.getOrDefault(section, List.of());
        if (paths.isEmpty()) {
            return new EncryptedBody(body, List.of());
        }
        Map<String, Object> copy = deepCopyMap(body);
        List<String> encrypted = new ArrayList<>();
        for (String path : paths) {
            for (Leaf leaf : walk(copy, split(path))) {
                Object value = leaf.holder().get(leaf.key());
                if (value == null || isEncrypted(value)) {
                    continue;
                }
                String wrap;
                String plaintext;
                if (value instanceof String) {
                    wrap = "str";
                    plaintext = (String) value;
                } else {
                    wrap = "obj";
                    plaintext = PythonJson.dumps(value, false, PythonJson.DEFAULT_ITEM_SEPARATOR,
                            PythonJson.DEFAULT_KEY_SEPARATOR);
                }
                String cipher = CryptoPrimitives.aesGcmEncrypt(dek, plaintext);
                leaf.holder().put(leaf.key(), ENC_PREFIX + "dek:" + wrap + ":" + cipher);
                encrypted.add(section + "." + path);
            }
        }
        return new EncryptedBody(copy, encrypted);
    }

    /**
     * Wraps the DEK with the Gateway's encryption public key.
     *
     * @param gatewayPublicRaw Gateway X25519 public key (raw32)
     * @param dek data key
     * @return (epk_b64, wrapped_dek_b64)
     */
    public static WrappedDek wrapDekForGateway(byte[] gatewayPublicRaw, byte[] dek) {
        CryptoPrimitives.WrappedKey wrapped = CryptoPrimitives.wrapDek(gatewayPublicRaw, dek);
        return new WrappedDek(CryptoPrimitives.b64e(wrapped.epk()), CryptoPrimitives.b64e(wrapped.wrapped()));
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopy(Object value) {
        if (value instanceof Map) {
            return deepCopyMap((Map<String, Object>) value);
        }
        if (value instanceof List) {
            List<Object> out = new ArrayList<>(((List<Object>) value).size());
            for (Object item : (List<Object>) value) {
                out.add(deepCopy(item));
            }
            return out;
        }
        return value;
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> value) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : value.entrySet()) {
            out.put(entry.getKey(), deepCopy(entry.getValue()));
        }
        return out;
    }
}
