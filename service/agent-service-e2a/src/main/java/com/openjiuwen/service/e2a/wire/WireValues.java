/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Value coercion shared by the wire codecs.
 *
 * <p>The coercion follows the gateway's Python client: truthiness of a non-boolean value follows Python's
 * {@code bool()}, and a numeric timestamp is read as epoch seconds.
 *
 * @since 2026-12-18
 */
final class WireValues {

    private WireValues() {
    }

    static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }

    static String textOr(Object value, String fallback) {
        String text = text(value);
        return text == null ? fallback : text;
    }

    static boolean truthy(Object value, boolean isFallbackValue) {
        if (value == null) {
            return isFallbackValue;
        }
        if (value instanceof Boolean isParsed) {
            return isParsed;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0D;
        }
        if (value instanceof CharSequence chars) {
            return chars.length() > 0;
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    static boolean isEmpty(Object value) {
        if (value instanceof Collection<?> collection) {
            return collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        return false;
    }

    /**
     * Normalize a timestamp. A number is read as epoch seconds and rendered as an ISO-8601 instant; other
     * values are kept as text.
     *
     * @param raw raw timestamp value
     * @return normalized text, or null when absent
     */
    static String timestamp(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            double seconds = number.doubleValue();
            long whole = (long) seconds;
            long nanos = Math.round((seconds - whole) * 1_000_000_000L);
            return Instant.ofEpochSecond(whole, nanos).toString();
        }
        return text(raw);
    }

    static Map<String, Object> objectMap(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    static int integer(Object raw, int fallback) {
        if (raw instanceof Number number) {
            return (int) number.doubleValue();
        }
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(raw).strip());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
