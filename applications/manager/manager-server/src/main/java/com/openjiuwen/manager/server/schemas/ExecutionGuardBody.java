/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/schemas/execution_guard_body.py.
 *
 * <p>Validation of the execution guard {@code body}. Manager and Gateway each hold a copy of the same rules: before
 * writing, bodies with missing fields, out-of-range values or unknown keys are rejected. Gateway copy:
 * {@code agent_gateway.enterprise.config.manager_config.schemas.execution_guard_body}. Failures throw
 * {@link IllegalArgumentException} with the exact Python {@code ValueError} message.
 *
 * @since 2026-12-18
 */
public final class ExecutionGuardBody {
    private static final Set<String> TOP_FIELDS = orderedSet("model_anomaly_detection_rail", "circuit_breaker");
    private static final Set<String> RAIL_FIELDS = orderedSet(
        "enabled",
        "max_retries",
        "transient_max_retries",
        "repeat_min_pattern_chars",
        "repeat_max_pattern_chars",
        "repeat_min_count",
        "repeat_min_total_chars",
        "repeat_window_chars",
        "single_char_repeat_count",
        "tool_loop_compact");
    private static final Set<String> COMPACT_FIELDS = orderedSet(
        "enabled",
        "consecutive_threshold",
        "bailout_threshold");
    private static final Set<String> BREAKER_FIELDS = orderedSet(
        "enabled",
        "warning_threshold",
        "critical_threshold",
        "global_breaker_threshold",
        "unknown_tool_threshold");

    /** Default execution guard body ({@code DEFAULT_EXECUTION_GUARD_BODY}); deeply unmodifiable. */
    public static final Map<String, Object> DEFAULT_EXECUTION_GUARD_BODY = buildDefault(false);

    private ExecutionGuardBody() {
    }

    /**
     * Returns a fresh, mutable deep copy of {@link #DEFAULT_EXECUTION_GUARD_BODY} (Python callers deep-copy the
     * dict before mutating it).
     *
     * @return mutable default body
     */
    public static Map<String, Object> defaultExecutionGuardBody() {
        return buildDefault(true);
    }

    private static Map<String, Object> buildDefault(boolean mutable) {
        Map<String, Object> compact = new LinkedHashMap<>();
        compact.put("enabled", true);
        compact.put("consecutive_threshold", 4);
        compact.put("bailout_threshold", 3);
        Map<String, Object> rail = new LinkedHashMap<>();
        rail.put("enabled", true);
        rail.put("max_retries", 2);
        rail.put("transient_max_retries", 3);
        rail.put("repeat_min_pattern_chars", 2);
        rail.put("repeat_max_pattern_chars", 64);
        rail.put("repeat_min_count", 6);
        rail.put("repeat_min_total_chars", 160);
        rail.put("repeat_window_chars", 1024);
        rail.put("single_char_repeat_count", 90);
        rail.put("tool_loop_compact", mutable ? compact : Collections.unmodifiableMap(compact));
        Map<String, Object> breaker = new LinkedHashMap<>();
        breaker.put("enabled", false);
        breaker.put("warning_threshold", 10);
        breaker.put("critical_threshold", 20);
        breaker.put("global_breaker_threshold", 30);
        breaker.put("unknown_tool_threshold", 10);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model_anomaly_detection_rail", mutable ? rail : Collections.unmodifiableMap(rail));
        body.put("circuit_breaker", mutable ? breaker : Collections.unmodifiableMap(breaker));
        return mutable ? body : Collections.unmodifiableMap(body);
    }

    /**
     * Validates the body and returns a copy that holds only the allowed fields.
     *
     * @param body raw body (a JSON object as {@code Map})
     * @return normalized body (insertion ordered, integers as {@link Integer})
     * @throws IllegalArgumentException with the Python message when the body is invalid
     */
    public static Map<String, Object> validateExecutionGuardBody(Object body) {
        if (!(body instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("body must be an object");
        }
        Map<String, Object> map = asStringMap((Map<?, ?>) body);
        requireExactFields(map, TOP_FIELDS, "body");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model_anomaly_detection_rail", validateRail(map.get("model_anomaly_detection_rail")));
        out.put("circuit_breaker", validateBreaker(map.get("circuit_breaker")));
        return out;
    }

    private static Map<String, Object> validateRail(Object value) {
        Map<String, Object> rail = requireObject(value, "model_anomaly_detection_rail");
        requireExactFields(rail, RAIL_FIELDS, "model_anomaly_detection_rail");
        Map<String, Object> compact = requireObject(rail.get("tool_loop_compact"), "tool_loop_compact");
        requireExactFields(compact, COMPACT_FIELDS, "tool_loop_compact");

        long repeatMax = requireInt(rail.get("repeat_max_pattern_chars"), "repeat_max_pattern_chars", 1);
        long repeatMin = requireInt(rail.get("repeat_min_pattern_chars"), "repeat_min_pattern_chars", 1);
        if (repeatMax < repeatMin) {
            throw new IllegalArgumentException("repeat_max_pattern_chars must be >= repeat_min_pattern_chars");
        }
        long repeatCount = requireInt(rail.get("repeat_min_count"), "repeat_min_count", 2);
        long repeatTotal = requireInt(rail.get("repeat_min_total_chars"), "repeat_min_total_chars", 1);
        long singleChar = requireInt(rail.get("single_char_repeat_count"), "single_char_repeat_count", 2);
        long minWindow = Math.max(Math.max(repeatMax * repeatCount, repeatTotal), singleChar);
        long window = requireInt(rail.get("repeat_window_chars"), "repeat_window_chars", 1);
        if (window < minWindow) {
            throw new IllegalArgumentException("repeat_window_chars must be >= " + minWindow);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", requireBool(rail.get("enabled"), "model_anomaly_detection_rail.enabled"));
        out.put("max_retries", toInt(requireInt(rail.get("max_retries"), "max_retries", 0)));
        out.put("transient_max_retries",
            toInt(requireInt(rail.get("transient_max_retries"), "transient_max_retries", 0)));
        out.put("repeat_min_pattern_chars", toInt(repeatMin));
        out.put("repeat_max_pattern_chars", toInt(repeatMax));
        out.put("repeat_min_count", toInt(repeatCount));
        out.put("repeat_min_total_chars", toInt(repeatTotal));
        out.put("repeat_window_chars", toInt(window));
        out.put("single_char_repeat_count", toInt(singleChar));
        Map<String, Object> compactOut = new LinkedHashMap<>();
        compactOut.put("enabled", requireBool(compact.get("enabled"), "tool_loop_compact.enabled"));
        compactOut.put("consecutive_threshold",
            toInt(requireInt(compact.get("consecutive_threshold"), "consecutive_threshold", 2)));
        compactOut.put("bailout_threshold",
            toInt(requireInt(compact.get("bailout_threshold"), "bailout_threshold", 0)));
        out.put("tool_loop_compact", compactOut);
        return out;
    }

    private static Map<String, Object> validateBreaker(Object value) {
        Map<String, Object> breaker = requireObject(value, "circuit_breaker");
        requireExactFields(breaker, BREAKER_FIELDS, "circuit_breaker");
        long warning = requireInt(breaker.get("warning_threshold"), "warning_threshold", 1);
        long critical = requireInt(breaker.get("critical_threshold"), "critical_threshold", 1);
        if (critical < warning) {
            throw new IllegalArgumentException("critical_threshold must be >= warning_threshold");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", requireBool(breaker.get("enabled"), "circuit_breaker.enabled"));
        out.put("warning_threshold", toInt(warning));
        out.put("critical_threshold", toInt(critical));
        out.put("global_breaker_threshold",
            toInt(requireInt(breaker.get("global_breaker_threshold"), "global_breaker_threshold", 1)));
        out.put("unknown_tool_threshold",
            toInt(requireInt(breaker.get("unknown_tool_threshold"), "unknown_tool_threshold", 1)));
        return out;
    }

    private static Map<String, Object> requireObject(Object value, String where) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(where + " must be an object");
        }
        return asStringMap(map);
    }

    private static void requireExactFields(Map<String, Object> value, Set<String> allowed, String where) {
        TreeSet<String> missing = new TreeSet<>(allowed);
        missing.removeAll(value.keySet());
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(where + " is missing fields: " + String.join(", ", missing));
        }
        TreeSet<String> unknown = new TreeSet<>(value.keySet());
        unknown.removeAll(allowed);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(where + " contains unknown fields: " + String.join(", ", unknown));
        }
    }

    private static boolean requireBool(Object value, String name) {
        if (!(value instanceof Boolean bool)) {
            throw new IllegalArgumentException(name + " must be a boolean");
        }
        return bool;
    }

    private static long requireInt(Object value, String name, long minimum) {
        return requireInt(value, name, minimum, CommonSchemas.INT32_MAX);
    }

    private static long requireInt(Object value, String name, long minimum, long maximum) {
        BigInteger number = integralValue(value)
            .orElseThrow(() -> new IllegalArgumentException(name + " must be an integer"));
        if (number.compareTo(BigInteger.valueOf(minimum)) < 0) {
            throw new IllegalArgumentException(name + " must be >= " + minimum);
        }
        if (number.compareTo(BigInteger.valueOf(maximum)) > 0) {
            throw new IllegalArgumentException(name + " must be <= " + maximum);
        }
        return number.longValueExact();
    }

    /**
     * Python {@code isinstance(value, int) and not isinstance(value, bool)}: only integral JSON numbers qualify;
     * floats (even {@code 2.0}), booleans and strings are rejected.
     */
    private static Optional<BigInteger> integralValue(Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return Optional.of(BigInteger.valueOf(((Number) value).longValue()));
        }
        if (value instanceof BigInteger big) {
            return Optional.of(big);
        }
        // Float, Double and BigDecimal (Jackson float representations) are Python floats, not ints.
        return Optional.empty();
    }

    private static Integer toInt(long value) {
        return Math.toIntExact(value);
    }

    private static Map<String, Object> asStringMap(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    private static Set<String> orderedSet(String... values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(new ArrayList<>(List.of(values))));
    }
}
