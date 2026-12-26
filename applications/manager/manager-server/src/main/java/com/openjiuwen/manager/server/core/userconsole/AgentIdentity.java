/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/user_console/agent_identity.py.
 *
 * <p>Stable ID generation for agent identities. {@code agent_id} is a reversible encoding of
 * {@code runtime_template_id} and {@code agent_template_id}:
 * <ol>
 *   <li>Both template ids are UUIDs; without hyphens each is 16 bytes. An empty {@code runtime_template_id} is
 *       replaced by 16 {@code 0x00} bytes.</li>
 *   <li>They are concatenated to 32 bytes (256 bits).</li>
 *   <li>The result is encoded in base62 ({@code 0-9A-Za-z}) as a fixed 43-character string.</li>
 * </ol>
 *
 * <p>The encoding is injective: different template pairs never map to the same ID, so no collision fallback is
 * needed; the same input always gives the same output, independent of randomness, time and database state. The
 * alphabet contains no separators such as {@code -} or {@code _}. {@code agent_name} is still {@code agent_id}
 * with the {@code agent_} prefix.
 *
 * @since 2026-12-18
 */
public final class AgentIdentity {
    /** Length of an encoded agent id. */
    public static final int AGENT_ID_LENGTH = 43;

    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private static final BigInteger RADIX = BigInteger.valueOf(BASE62.length());

    private static final int UUID_BYTES = 16;

    private AgentIdentity() {
    }

    /**
     * Converts a UUID-shaped template id to 16 bytes.
     *
     * @param value template id
     * @return 16 bytes
     * @throws IllegalArgumentException when the value is not a UUID (Python {@code ValueError})
     */
    private static byte[] templateBytes(String value) {
        String text = (value == null ? "" : value).strip().toLowerCase(Locale.ROOT).replace("-", "");
        if (text.length() != UUID_BYTES * 2) {
            throw new IllegalArgumentException("template id is not a uuid: " + pyRepr(value));
        }
        return fromHex(text);
    }

    /**
     * Python {@code bytes.fromhex}: pairs of hex digits, optionally separated by ASCII whitespace.
     */
    private static byte[] fromHex(String text) {
        byte[] buffer = new byte[text.length() / 2];
        int count = 0;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B) {
                i++;
                continue;
            }
            if (i + 1 >= text.length()) {
                throw new IllegalArgumentException(
                        "non-hexadecimal number found in fromhex() arg at position " + (i + 1));
            }
            int hi = Character.digit(c, 16);
            if (hi < 0 || c > 0x7F) {
                throw new IllegalArgumentException("non-hexadecimal number found in fromhex() arg at position " + i);
            }
            char c2 = text.charAt(i + 1);
            int lo = Character.digit(c2, 16);
            if (lo < 0 || c2 > 0x7F) {
                throw new IllegalArgumentException(
                        "non-hexadecimal number found in fromhex() arg at position " + (i + 1));
            }
            buffer[count++] = (byte) ((hi << 4) | lo);
            i += 2;
        }
        byte[] out = new byte[count];
        System.arraycopy(buffer, 0, out, 0, count);
        return out;
    }

    private static String encodeBase62(byte[] payload) {
        BigInteger number = new BigInteger(1, payload);
        char[] digits = new char[AGENT_ID_LENGTH];
        for (int i = AGENT_ID_LENGTH - 1; i >= 0; i--) {
            BigInteger[] qr = number.divideAndRemainder(RADIX);
            number = qr[0];
            digits[i] = BASE62.charAt(qr[1].intValue());
        }
        if (number.signum() != 0) {
            throw new IllegalArgumentException("payload too large for agent id length");
        }
        return new String(digits);
    }

    /**
     * Computes the 43-character agent id from the two template ids.
     *
     * @param runtimeTemplateId runtime template id (UUID) or blank
     * @param agentTemplateId agent template id (UUID)
     * @return agent id
     * @throws IllegalArgumentException when a template id is not a UUID
     */
    public static String buildAgentId(String runtimeTemplateId, String agentTemplateId) {
        String runtime = (runtimeTemplateId == null ? "" : runtimeTemplateId).strip();
        byte[] runtimeBytes = runtime.isEmpty() ? new byte[UUID_BYTES] : templateBytes(runtime);
        byte[] agentBytes = templateBytes(agentTemplateId);
        byte[] payload = new byte[runtimeBytes.length + agentBytes.length];
        System.arraycopy(runtimeBytes, 0, payload, 0, runtimeBytes.length);
        System.arraycopy(agentBytes, 0, payload, runtimeBytes.length, agentBytes.length);
        return encodeBase62(payload);
    }

    /**
     * Agent name derived from the agent id.
     *
     * @param agentId agent id
     * @return {@code agent_<agentId>}
     */
    public static String buildAgentName(String agentId) {
        return "agent_" + agentId;
    }

    /**
     * Returns {@code (agent_id, agent_name)}; empty when no usable template id is available.
     *
     * @param runtimeTemplateId runtime template id or blank
     * @param agentTemplateId agent template id
     * @return pair of agent id (key) and agent name (value), or empty
     */
    public static Optional<Map.Entry<String, String>> tryBuildAgentIdentity(String runtimeTemplateId,
            String agentTemplateId) {
        if ((agentTemplateId == null ? "" : agentTemplateId).strip().isEmpty()) {
            return Optional.empty();
        }
        String agentId;
        try {
            agentId = buildAgentId(runtimeTemplateId, agentTemplateId);
        } catch (IllegalArgumentException exc) {
            // Python: except ValueError -> None (template id is not a UUID).
            return Optional.empty();
        }
        return Optional.of(new AbstractMap.SimpleImmutableEntry<>(agentId, buildAgentName(agentId)));
    }

    /** Python {@code repr()} of a string (single quotes unless the text contains one). */
    private static String pyRepr(String value) {
        if (value == null) {
            return "None";
        }
        if (value.contains("'") && !value.contains("\"")) {
            return "\"" + value.replace("\\", "\\\\") + "\"";
        }
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
