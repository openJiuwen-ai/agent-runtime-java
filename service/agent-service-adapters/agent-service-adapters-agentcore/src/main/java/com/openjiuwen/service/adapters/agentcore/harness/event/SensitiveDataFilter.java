/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks sensitive data before it crosses the wire or is persisted.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-common} module, {@code common} package. The
 * private repository also ships a Logback {@code MessageConverter} that applies this filter to every log line;
 * that converter belongs to the private repository's logging setup and is not migrated, because this repository
 * logs through SLF4J directly.
 *
 * <p>Sensitive values are masked with a SHA-256 fingerprint suffix ({@code ******(fp:xxxxxxxx)}) so the same key
 * produces a stable, correlatable identifier without revealing the original value.
 *
 * @since 2026-12-18
 */
public final class SensitiveDataFilter {
    private static final String MASK = "******";

    private static final int MAX_DEPTH = 20;

    private static final int MAX_ITEMS = 1000;

    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(?i).*(password|passwd|pwd|secret|token|api[_-]?key|authorization|credential|private[_-]?key).*");

    private static final Pattern KV_SENSITIVE_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])"
                    + "(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?token|"
                    + "refresh[_-]?token|user[_-]?id|userid)"
                    + "(?![A-Za-z0-9])(\\s*[:=]\\s*)([\"']?)([^,\\s\"'\\]}]+)([\"']?)");

    /**
     * The {@code Authorization} value is two-part ({@code <scheme> <credentials>}, for example
     * {@code Bearer <token>} or {@code Basic <credentials>}). The general key-value rule stops at the first
     * whitespace, which would mask only the scheme word and leave the credentials in the clear, so this key
     * gets a rule whose value absorbs an optional scheme prefix.
     */
    private static final Pattern AUTHORIZATION_KV_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])(authorization)(?![A-Za-z0-9])(\\s*[:=]\\s*)([\"']?)"
                    + "((?:[A-Za-z][A-Za-z0-9-]*\\s+)?[A-Za-z0-9\\-._~+/=]+)([\"']?)");

    private static final Pattern NAMED_SENSITIVE_KV_PATTERN = Pattern.compile(
            "(?i)([\"']?[A-Za-z0-9_.-]*"
                    + "(?:token|secret|password|passwd|pwd|api[_-]?key|authorization|"
                    + "credential|private[_-]?key|user[_-]?id|userid)"
                    + "[A-Za-z0-9_.-]*[\"']?\\s*[:=]\\s*)([\"'])(.*?)(\\2)");

    private static final Pattern BEARER_PATTERN = Pattern.compile(
            "(?i)\\b(Bearer\\s+)([A-Za-z0-9\\-._~+/]+=*)");

    private static final Pattern DATA_IMAGE_PATTERN = Pattern.compile(
            "data:image/[^;]+;base64,[A-Za-z0-9+/=]+");

    private static final Pattern ALREADY_MASKED_PATTERN = Pattern.compile(
            "^" + Pattern.quote(MASK) + "(\\(fp:[0-9a-f]{8}\\))?$");

    private static final List<Pattern> SENSITIVE_CREDENTIAL_PATTERNS = List.of(
            // JWT: the header segment always starts with the base64 encoding of "{\""
            Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b"),
            // OpenAI key
            Pattern.compile("\\bsk-[A-Za-z0-9]{8,}\\b"),
            // GitHub personal access token
            Pattern.compile("\\bghp_[A-Za-z0-9]{20,}\\b"),
            // GitLab personal access token
            Pattern.compile("\\bglpat-[A-Za-z0-9_-]{20,}\\b"));

    private static final List<Pattern> SENSITIVE_PII_PATTERNS = List.of(
            // email address
            Pattern.compile("\\b[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[A-Za-z]{2,}\\b"),
            // China mobile number
            Pattern.compile("(?<!\\d)(?:\\+?86[-\\s]?)?1[3-9]\\d{9}(?!\\d)"),
            // China resident identity number: 18 characters, the last may be X
            Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)"));

    private SensitiveDataFilter() {
    }

    /**
     * Mask every known sensitive pattern in a text.
     *
     * @param text the raw text; {@code null} and empty text are returned unchanged
     * @return the masked text
     */
    public static String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return sanitizeLogText(text);
    }

    /**
     * Recursively sanitize a JSON-compatible value.
     *
     * @param value a String, Map, Iterable, array or scalar; {@code null} is returned unchanged
     * @return a sanitized copy, or the value itself when it is a number or a boolean
     */
    public static Object sanitizeValue(Object value) {
        return sanitizeValue(value, 0);
    }

    private static Object sanitizeValue(Object value, int depth) {
        if (value == null) {
            return null;
        }
        if (depth > MAX_DEPTH) {
            return "[truncated]";
        }
        if (value instanceof String text) {
            return sanitize(text);
        }
        if (value instanceof Map<?, ?> source) {
            return sanitizeMap(source, depth);
        }
        if (value instanceof Iterable<?> source) {
            return sanitizeIterable(source, depth);
        }
        if (value.getClass().isArray()) {
            return sanitizeArray(value, depth);
        }
        return value instanceof Number || value instanceof Boolean ? value : sanitize(String.valueOf(value));
    }

    private static Object sanitizeMap(Map<?, ?> source, int depth) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (count++ >= MAX_ITEMS) {
                sanitized.put("_truncated", true);
                break;
            }
            String key = String.valueOf(entry.getKey());
            Object item = entry.getValue();
            sanitized.put(key, SENSITIVE_KEY_PATTERN.matcher(key).matches()
                    ? maskedWithFp(item) : sanitizeValue(item, depth + 1));
        }
        return sanitized;
    }

    private static Object sanitizeIterable(Iterable<?> source, int depth) {
        List<Object> sanitized = new ArrayList<>();
        int count = 0;
        for (Object item : source) {
            if (count++ >= MAX_ITEMS) {
                sanitized.add("[truncated]");
                break;
            }
            sanitized.add(sanitizeValue(item, depth + 1));
        }
        return sanitized;
    }

    private static Object sanitizeArray(Object value, int depth) {
        List<Object> sanitized = new ArrayList<>();
        int length = Math.min(java.lang.reflect.Array.getLength(value), MAX_ITEMS);
        for (int i = 0; i < length; i++) {
            sanitized.add(sanitizeValue(java.lang.reflect.Array.get(value, i), depth + 1));
        }
        return sanitized;
    }

    /**
     * Apply the patterns in order: data-image base64, the two-part {@code Authorization} value, key-value pairs, quoted
     *       key-value pairs, Bearer tokens, credential prefixes (with fingerprint), then personal data (plain mask).
     *
     * @param text the text that may contain sensitive data
     * @return the text with every match of the patterns masked
     */
    static String sanitizeLogText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String masked = DATA_IMAGE_PATTERN.matcher(text)
                .replaceAll(Matcher.quoteReplacement("data:image/*;base64," + MASK));
        masked = replaceAll(masked, AUTHORIZATION_KV_PATTERN, matcher -> matcher.group(1) + matcher.group(2)
                + matcher.group(3) + maskedWithFp(matcher.group(4)) + matcher.group(5));
        masked = replaceAll(masked, KV_SENSITIVE_PATTERN, matcher -> matcher.group(1) + matcher.group(2)
                + matcher.group(3) + maskedWithFp(matcher.group(4)) + matcher.group(5));
        masked = replaceAll(masked, NAMED_SENSITIVE_KV_PATTERN, matcher -> matcher.group(1) + matcher.group(2)
                + maskedWithFp(matcher.group(3)) + matcher.group(4));
        masked = replaceAll(masked, BEARER_PATTERN, matcher -> matcher.group(1)
                + maskedWithFp(matcher.group(2)));
        for (Pattern pattern : SENSITIVE_CREDENTIAL_PATTERNS) {
            masked = replaceAll(masked, pattern, matcher -> maskedWithFp(matcher.group(0)));
        }
        for (Pattern pattern : SENSITIVE_PII_PATTERNS) {
            masked = pattern.matcher(masked).replaceAll(Matcher.quoteReplacement(MASK));
        }
        return masked;
    }

    private static String replaceAll(String source, Pattern pattern,
            java.util.function.Function<Matcher, String> replacement) {
        Matcher matcher = pattern.matcher(source);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement.apply(matcher)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /**
     * Mask a value and attach its fingerprint.
     *
     * @param value the value to mask
     * @return {@code ******(fp:xxxxxxxx)}, or the plain mask when the value is empty or fingerprinting fails
     */
    static String maskedWithFp(Object value) {
        String text;
        try {
            text = value == null ? "" : String.valueOf(value);
        } catch (Exception ignored) {
            return MASK;
        }
        if (isAlreadyMasked(text)) {
            return text;
        }
        String fingerprint = fingerprint(text);
        return fingerprint.isEmpty() ? MASK : MASK + "(fp:" + fingerprint + ")";
    }

    /**
     * Whether a value is already a masked product, so that it is not fingerprinted a second time.
     *
     * @param value the value to test
     * @return {@code true} when the value is a plain mask or a mask with fingerprint
     */
    static boolean isAlreadyMasked(Object value) {
        if (value == null) {
            return false;
        }
        String text;
        try {
            text = String.valueOf(value);
        } catch (Exception ignored) {
            return false;
        }
        return !text.isEmpty() && ALREADY_MASKED_PATTERN.matcher(text).matches();
    }

    /**
     * Return the first eight hex characters of the SHA-256 digest of a value.
     *
     * @param value the value to fingerprint
     * @return eight hex characters, or an empty string when the value is empty or the digest is unavailable
     */
    static String fingerprint(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.substring(0, 8);
        } catch (NoSuchAlgorithmException ignored) {
            return "";
        }
    }
}
