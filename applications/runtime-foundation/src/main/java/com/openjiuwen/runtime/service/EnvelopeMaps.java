/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Helpers shared by the {@code from_dict} ports of service/envelope.py.
 *
 * @since 2026-12-18
 */
final class EnvelopeMaps {
    private EnvelopeMaps() {
    }

    /**
     * Python {@code d[key]}: a missing key raises KeyError, rendered as {@code 'key'}.
     */
    static Object require(Map<String, ?> data, String key) {
        if (!data.containsKey(key)) {
            throw new IllegalArgumentException("'" + key + "'");
        }
        return data.get(key);
    }

    /**
     * Python {@code d.get(key) or {}} for a nested mapping.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOrEmpty(Map<String, ?> data, String key) {
        Object value = data.get(key);
        if (value instanceof Map && !((Map<?, ?>) value).isEmpty()) {
            return new LinkedHashMap<>((Map<String, Object>) value);
        }
        if (value == null || value instanceof Map) {
            return new LinkedHashMap<>();
        }
        throw new IllegalArgumentException("'" + value.getClass().getSimpleName() + "' object is not a mapping");
    }

    static String optString(Map<String, ?> data, String key) {
        Object value = data.get(key);
        return value == null ? null : value.toString();
    }

    static Double optDouble(Map<String, ?> data, String key) {
        Object value = data.get(key);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        Double result = null;
        if (value != null) {
            result = Double.valueOf(value.toString());
        }
        return result;
    }
}
