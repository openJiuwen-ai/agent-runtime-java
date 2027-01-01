/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Computes the tenant key of an enterprise request from the identity triple the protocol layer handed over.
 *
 * <p>The algorithm is the one of the gateway's {@code agent_gateway/common/tenant_key.py}: every value loses
 * its leading and trailing whitespace, an empty result becomes {@code default}, the three values join with
 * {@code ::} in the order group, bot, user, and the joined string hashes to a lowercase MD5 hex digest
 * (design D11, section 5.15). Two kernels that receive the same identity must resolve the same key, which is
 * why the whitespace rule below deliberately deviates from the JDK.
 *
 * <p>Whitespace is removed per the Unicode {@code White_Space} property, the rule Python's {@code str.strip()}
 * follows. {@link String#strip()} is not used: it tests {@link Character#isWhitespace(int)}, which keeps the
 * no-break spaces U+00A0, U+2007 and U+202F, while Python strips them. A request header realistically never
 * carries those characters, but acceptance criterion A30 demands a byte-for-byte match with Python, so the
 * value domain does not keep a gap.
 *
 * <p>The class holds no state; every call recomputes the digest. The key is an opaque identifier: it never
 * enters an answer and is never logged (invariant I16), except as the start of the state of an OAuth login, which has
 * the format of the Python kernel, and in the agent manager creation line of the tenant agent pool, which both
 * kernels write for the swarm_ee log readers.
 *
 * @since 2026-12-21
 */
public final class TenantKey {
    /**
     * Value a missing or blank identity part normalizes to.
     */
    public static final String DEFAULT_PART = "default";

    /**
     * Separator between the three parts of the joined identity.
     */
    private static final String SEPARATOR = "::";

    private TenantKey() {
    }

    /**
     * Builds the tenant key of an identity triple. {@code null} and whitespace-only values become
     * {@code default}, so three missing headers still yield the key of {@code "default::default::default"}.
     *
     * @param groupId raw {@code X-Group-Id} header value, may be null
     * @param botId   raw {@code X-Bot-Id} header value, may be null
     * @param userId  raw {@code X-User-Id} header value, may be null
     * @return the 32-character lowercase MD5 hex digest
     */
    public static String of(String groupId, String botId, String userId) {
        String raw = String.join(SEPARATOR, normalize(groupId), normalize(botId), normalize(userId));
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is unavailable", e);
        }
    }

    /**
     * Normalizes one identity part using the same rule as {@link #of(String, String, String)}.
     *
     * @param value raw identity part, may be {@code null}
     * @return normalized part, never {@code null}
     */
    public static String normalizePart(String value) {
        return normalize(value);
    }

    /**
     * Normalizes one identity part the way Python's {@code normalize_tenant_key_part} does: a null value or
     * one that is empty after stripping becomes {@code default}, anything else is returned stripped.
     *
     * @param value raw value, may be null
     * @return the normalized part, never null
     */
    private static String normalize(String value) {
        if (value == null) {
            return DEFAULT_PART;
        }
        String stripped = stripUnicodeWhitespace(value);
        return stripped.isEmpty() ? DEFAULT_PART : stripped;
    }

    /**
     * Strips leading and trailing white space per the Unicode {@code White_Space} property. The property's
     * code points are listed explicitly, which keeps the rule auditable against Python's behaviour.
     *
     * @param value the string to strip, never null
     * @return the string without its white-space ends
     */
    private static String stripUnicodeWhitespace(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isUnicodeWhiteSpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isUnicodeWhiteSpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    /**
     * Tells whether a code point has the Unicode {@code White_Space} property. Every listed code point is
     * on the basic multilingual plane, so a char comparison suffices.
     *
     * @param codePoint the code point to test
     * @return whether the code point is white space
     */
    private static boolean isUnicodeWhiteSpace(int codePoint) {
        // tab, line feed, vertical tab, form feed, carriage return
        return (codePoint >= 0x09 && codePoint <= 0x0D)
                || (codePoint >= 0x1C && codePoint <= 0x1F) // file, group, record, unit separators
                || codePoint == 0x20 // space
                || codePoint == 0x85 // next line
                || codePoint == 0xA0 // no-break space
                || codePoint == 0x1680 // Ogham space mark
                || (codePoint >= 0x2000 && codePoint <= 0x200A) // en quad .. hair space
                || codePoint == 0x2028 // line separator
                || codePoint == 0x2029 // paragraph separator
                || codePoint == 0x202F // narrow no-break space
                || codePoint == 0x205F // medium mathematical space
                || codePoint == 0x3000; // ideographic space
    }
}
