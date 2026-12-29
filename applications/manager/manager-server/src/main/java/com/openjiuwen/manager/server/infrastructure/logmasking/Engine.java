/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.logmasking;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Port of manager_server/infrastructure/log_masking/engine.py.
 *
 * <p>Log masking: built-in rule seeds and CRUD validation (the Manager does not mask at runtime; the
 * Gateway does).
 *
 * <p>The built-in rules and validation constants must stay identical to the Gateway's
 * {@code jiuwenswarm.infrastructure.log_masking.engine}; otherwise, after the seed is pushed, the Gateway falls
 * back to its defaults or behaviour drifts across hot reloads. The regex sources below are therefore the exact
 * Python sources; {@link #compilePythonRegex(String)} translates them for local (Java) checks only.
 *
 * <p>Python {@code ValueError} maps to {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
public final class Engine {
    /** Default replacement text. */
    public static final String DEFAULT_REPLACEMENT = "******";

    /** Maximum pattern length (in characters). */
    public static final int MAX_PATTERN_LENGTH = 512;

    /** Maximum replacement length (in characters). */
    public static final int MAX_REPLACEMENT_LENGTH = 64;

    private static final Pattern RULE_ID_RE = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");

    private static final double PATTERN_PERF_SAMPLE_LIMIT_SEC = 0.05;

    private static final List<String> PATTERN_PERF_PROBE_SAMPLES = List.of(
            "x".repeat(19) + "z",
            "a".repeat(19) + "!",
            "abc sample line with token=value",
            "b".repeat(28) + "!",
            "x=\"".repeat(30) + "password=");

    private static final Pattern UNSAFE_WILDCARD_QUANTIFIER_RE = Pattern.compile(
            "\\(\\.\\*\\)\\*|\\(\\.\\+\\)\\+|\\(\\.\\*\\)\\+|\\(\\.\\+\\)\\*");

    // token/credential use (?![a-z0-9]) so that tokens_used / credentialing etc. are not masked.
    private static final String SENSITIVE_KW = "password|passwd|pwd|secret|token(?![a-z0-9])|api[_-]?key|"
            + "access[_-]?token|refresh[_-]?token|authorization|credentials?|private[_-]?key|user[_-]?id";

    // Value: a quoted string, or a scalar that does not start a JSON structure (so that
    // `"credentials": {` is not swallowed as a whole).
    private static final String KV_SENSITIVE_PATTERN = "(?i)(?P<prefix>[\"\\']?[\\w.-]{0,128}(?:" + SENSITIVE_KW
            + ")[\\w.-]{0,128}[\"\\']?\\s*[:=]\\s*)"
            + "(?P<val>\"[^\"]*\"|\\'[^\\']*\\'|[^,\\s\"\\'\\}\\]\\{\\[]+)";

    private static final String KV_SENSITIVE_REPLACEMENT = "\\g<prefix>" + DEFAULT_REPLACEMENT;

    // Smaller priority runs first. Order: large data-uri -> PII (no fingerprint) -> sensitive KV (fingerprint).
    private static final List<CompiledMaskingRule> BUILTIN_RULES = List.of(
            rule("builtin_data_image", "data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=]+",
                    "data:image/*;base64,******", "Data URI Image", 10, false),
            // --- PII (email / mobile / ID card): plain mask, no fingerprint ---
            rule("builtin_email", "\\b[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[A-Za-z]{2,}\\b",
                    DEFAULT_REPLACEMENT, "Email", 20, false),
            rule("builtin_cn_mobile", "(?<!\\d)(?:\\+?86[-\\s]?)?1[3-9]\\d{9}(?!\\d)",
                    DEFAULT_REPLACEMENT, "Mobile Number", 30, false),
            rule("builtin_cn_id_card", "(?<!\\d)\\d{17}[\\dXx](?!\\d)",
                    DEFAULT_REPLACEMENT, "ID Card", 40, false),
            rule("builtin_kv_sensitive", KV_SENSITIVE_PATTERN, KV_SENSITIVE_REPLACEMENT, "Sensitive KV", 50, true));

    private Engine() {
    }

    private static CompiledMaskingRule rule(String ruleId, String pattern, String replacement, String name,
            int priority, boolean withFingerprint) {
        return new CompiledMaskingRule(ruleId, pattern, compilePythonRegex(pattern), replacement, name, priority,
                withFingerprint);
    }

    /**
     * Returns the built-in rules (smaller priority runs first), used to seed an instance.
     *
     * @return a new mutable list of the built-in rules
     */
    public static List<CompiledMaskingRule> compiledDefaultRules() {
        return new ArrayList<>(BUILTIN_RULES);
    }

    /**
     * Normalises and validates a rule id.
     *
     * @param ruleId raw rule id
     * @return the stripped rule id
     * @throws IllegalArgumentException when not 1-64 chars of {@code [A-Za-z0-9_.-]}
     */
    public static String normalizeRuleId(String ruleId) {
        String normalized = ruleId == null ? "" : ruleId.strip();
        if (normalized.isEmpty() || !RULE_ID_RE.matcher(normalized).matches()) {
            throw new IllegalArgumentException("rule_id must be 1-64 chars of [A-Za-z0-9_.-]");
        }
        return normalized;
    }

    /**
     * Normalises a replacement; empty becomes {@link #DEFAULT_REPLACEMENT}.
     *
     * @param value raw replacement, may be {@code null}
     * @return the normalised replacement
     * @throws IllegalArgumentException when it contains newlines or is too long
     */
    public static String normalizeReplacement(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) {
            text = DEFAULT_REPLACEMENT;
        }
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("replacement must not contain newlines");
        }
        if (text.codePointCount(0, text.length()) > MAX_REPLACEMENT_LENGTH) {
            throw new IllegalArgumentException("replacement must be at most " + MAX_REPLACEMENT_LENGTH + " chars");
        }
        return text;
    }

    /**
     * Statically rejects obvious ReDoS structures (such as {@code (.*)*}).
     *
     * @param pattern pattern source
     * @throws IllegalArgumentException when an unsafe nested wildcard quantifier is present
     */
    public static void validatePatternStructure(String pattern) {
        if (UNSAFE_WILDCARD_QUANTIFIER_RE.matcher(pattern).find()) {
            throw new IllegalArgumentException("pattern contains unsafe nested wildcard quantifiers like (.*)*");
        }
    }

    /**
     * Rejects custom patterns that are too slow on the probe samples (ReDoS guard), default limit 50 ms.
     *
     * @param pattern compiled pattern
     * @throws IllegalArgumentException when a probe sample exceeds the limit
     */
    public static void validatePatternPerformance(Pattern pattern) {
        validatePatternPerformance(pattern, PATTERN_PERF_SAMPLE_LIMIT_SEC);
    }

    /**
     * Rejects custom patterns that are too slow on the probe samples (ReDoS guard).
     *
     * <p>Unlike Python, the substitution is aborted as soon as the limit is exceeded (the input is wrapped in a
     * deadline-checking {@link CharSequence}), so a catastrophic pattern cannot hang the request thread.
     *
     * @param pattern compiled pattern
     * @param limitSec time limit per sample in seconds
     * @throws IllegalArgumentException when a probe sample exceeds the limit
     */
    public static void validatePatternPerformance(Pattern pattern, double limitSec) {
        long limitNanos = (long) (limitSec * 1_000_000_000L);
        for (String sample : PATTERN_PERF_PROBE_SAMPLES) {
            long t0 = System.nanoTime();
            boolean aborted = false;
            try {
                pattern.matcher(new DeadlineCharSequence(sample, t0 + limitNanos)).replaceAll("***");
            } catch (DeadlineExceeded ex) {
                aborted = true;
            }
            long elapsed = System.nanoTime() - t0;
            if (aborted || elapsed > limitNanos) {
                String ms = new BigDecimal(limitSec * 1000).setScale(0, RoundingMode.HALF_EVEN).toPlainString();
                throw new IllegalArgumentException(
                        "pattern too slow (>" + ms + "ms on probe sample len=" + sample.length() + ")");
            }
        }
    }

    /**
     * Validates a pattern with both structure and performance checks.
     *
     * @param pattern pattern source
     * @return the stripped pattern
     * @throws IllegalArgumentException when invalid
     */
    public static String validatePattern(String pattern) {
        return validatePattern(pattern, true, true);
    }

    /**
     * Validates a custom masking pattern (Python regex syntax).
     *
     * @param pattern pattern source
     * @param checkStructure run {@link #validatePatternStructure(String)}
     * @param checkPerformance run {@link #validatePatternPerformance(Pattern)}
     * @return the stripped pattern
     * @throws IllegalArgumentException when invalid
     */
    public static String validatePattern(String pattern, boolean checkStructure, boolean checkPerformance) {
        String text = pattern == null ? "" : pattern.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("pattern is required");
        }
        if (text.codePointCount(0, text.length()) > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("pattern must be at most " + MAX_PATTERN_LENGTH + " chars");
        }
        Pattern compiled;
        try {
            compiled = compilePythonRegex(text);
        } catch (PatternSyntaxException ex) {
            throw new IllegalArgumentException(
                    "invalid regex pattern: " + ex.getDescription() + " at position " + ex.getIndex(), ex);
        }
        if (checkStructure) {
            validatePatternStructure(text);
        }
        if (checkPerformance) {
            validatePatternPerformance(compiled);
        }
        return text;
    }

    /**
     * Compiles a Python {@code re} pattern with Java regex, translating the syntax that differs: named groups
     * {@code (?P<name>...)} / {@code (?P=name)}, {@code \Z}, {@code {,m}} and a literal {@code {} that is not a
     * quantifier, and a literal {@code [} / {@code &&} inside a character class. Python {@code str} patterns are
     * Unicode-aware, so {@link Pattern#UNICODE_CHARACTER_CLASS} is set.
     *
     * @param pythonPattern Python regex source
     * @return the compiled Java pattern
     * @throws PatternSyntaxException when the pattern is invalid
     */
    public static Pattern compilePythonRegex(String pythonPattern) {
        return Pattern.compile(translate(pythonPattern), Pattern.UNICODE_CHARACTER_CLASS);
    }

    private static String translate(String src) {
        StringBuilder out = new StringBuilder();
        Map<String, String> groupNames = new HashMap<>();
        boolean inClass = false;
        int i = 0;
        while (i < src.length()) {
            char c = src.charAt(i);
            if (c == '\\' && i + 1 < src.length()) {
                char e = src.charAt(i + 1);
                out.append('\\').append(e == 'Z' ? 'z' : e);
                i += 2;
                continue;
            }
            if (inClass) {
                if (c == ']') {
                    inClass = false;
                    out.append(c);
                } else if (c == '[') {
                    out.append("\\[");
                } else if (c == '&' && i + 1 < src.length() && src.charAt(i + 1) == '&') {
                    out.append("\\&\\&");
                    i++;
                } else {
                    out.append(c);
                }
                i++;
                continue;
            }
            if (c == '[') {
                inClass = true;
                out.append(c);
                i++;
                if (i < src.length() && src.charAt(i) == '^') {
                    out.append('^');
                    i++;
                }
                if (i < src.length() && src.charAt(i) == ']') {
                    out.append("\\]");
                    i++;
                }
                continue;
            }
            if (src.startsWith("(?P<", i)) {
                int close = src.indexOf('>', i + 4);
                if (close > 0) {
                    out.append("(?<").append(javaGroupName(src.substring(i + 4, close), groupNames)).append('>');
                    i = close + 1;
                    continue;
                }
            }
            if (src.startsWith("(?P=", i)) {
                int close = src.indexOf(')', i + 4);
                if (close > 0) {
                    out.append("\\k<").append(javaGroupName(src.substring(i + 4, close), groupNames)).append('>');
                    i = close + 1;
                    continue;
                }
            }
            if (c == '{') {
                int close = src.indexOf('}', i);
                String body = close > 0 ? src.substring(i + 1, close) : "";
                if (close > 0 && body.matches("\\d+|\\d+,\\d*|,\\d+")) {
                    out.append('{').append(body.startsWith(",") ? "0" + body : body).append('}');
                    i = close + 1;
                } else {
                    out.append("\\{");
                    i++;
                }
                continue;
            }
            if (c == '}') {
                out.append("\\}");
                i++;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String javaGroupName(String pythonName, Map<String, String> names) {
        return names.computeIfAbsent(pythonName, n -> {
            String alnum = n.replaceAll("[^A-Za-z0-9]", "");
            String base = alnum.isEmpty() || !Character.isLetter(alnum.charAt(0)) ? "g" + alnum : alnum;
            return n.equals(base) ? base : base + "x" + names.size();
        });
    }

    /**
     * Signals that the performance probe exceeded its deadline.
     *
     * <p>Port of manager_server/infrastructure/log_masking/engine.py (timing of {@code pattern.sub}).
     */
    private static final class DeadlineExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DeadlineExceeded() {
            super("deadline exceeded", null, false, false);
        }
    }

    /**
     * Character sequence that aborts regex matching once a deadline has passed.
     *
     * <p>Port of manager_server/infrastructure/log_masking/engine.py (timing of {@code pattern.sub}).
     */
    private static final class DeadlineCharSequence implements CharSequence {
        private final String text;

        private final long deadlineNanos;

        DeadlineCharSequence(String text, long deadlineNanos) {
            this.text = text;
            this.deadlineNanos = deadlineNanos;
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public char charAt(int index) {
            if (System.nanoTime() > deadlineNanos) {
                throw new DeadlineExceeded();
            }
            return text.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new DeadlineCharSequence(text.substring(start, end), deadlineNanos);
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
