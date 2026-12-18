/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/schemas/a2ui_fields.py (helpers shared by a2ui_fields.py, advanced_config_fields.py and
 * recommendation_fields.py, which repeat the same switch/data checks).
 *
 * <p>Also reproduces the bits of Python formatting ({@code str()}, {@code repr()}) that end up in error messages.
 *
 * @since 2026-12-18
 */
final class FieldSupport {
    private FieldSupport() {
    }

    /**
     * Builds an unmodifiable insertion-ordered map from alternating key/value arguments.
     *
     * @param keyValues alternating String keys and Boolean values
     * @return the map
     */
    static Map<String, Boolean> orderedBooleans(Object... keyValues) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], (Boolean) keyValues[i + 1]);
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * Mirrors {@code if data is None: return None; if not isinstance(data, dict): raise ValueError(...)}.
     *
     * @param data raw value
     * @param message ValueError message
     * @return the object, or empty
     */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> validateObjectOrNull(Object data, String message) {
        if (data == null) {
            return Optional.empty();
        }
        if (!(data instanceof Map)) {
            throw new IllegalArgumentException(message);
        }
        return Optional.of((Map<String, Object>) data);
    }

    /**
     * Shared loop of the {@code normalize_*_switches} functions.
     *
     * @param payload request payload
     * @param fields switch keys in order
     * @param prefix message prefix (e.g. {@code a2ui_template})
     * @param requireAll whether every key must be present
     * @return normalized switches
     */
    static Map<String, Boolean> normalizeSwitches(
        Map<String, ?> payload, List<String> fields, String prefix, boolean requireAll) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (String key : fields) {
            if (!payload.containsKey(key)) {
                if (requireAll) {
                    throw new IllegalArgumentException(prefix + " missing required field " + pyRepr(key));
                }
                continue;
            }
            Object value = payload.get(key);
            if (!(value instanceof Boolean)) {
                throw new IllegalArgumentException(prefix + "." + key + " must be a boolean");
            }
            out.put(key, (Boolean) value);
        }
        return out;
    }

    /**
     * Python {@code str(raw if raw is not None else "")}.
     *
     * @param raw value
     * @return string form
     */
    static String pyStr(Object raw) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof Boolean) {
            return ((Boolean) raw) ? "True" : "False";
        }
        return String.valueOf(raw);
    }

    /**
     * Python {@code repr()} of a string.
     *
     * @param value string
     * @return quoted form
     */
    static String pyRepr(String value) {
        String escaped = value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
        if (escaped.indexOf('\'') >= 0 && escaped.indexOf('"') < 0) {
            return "\"" + escaped + "\"";
        }
        return "'" + escaped.replace("'", "\\'") + "'";
    }

    /**
     * Python {@code repr(sorted(values))} for strings.
     *
     * @param values strings
     * @return list repr
     */
    static String pySortedList(Collection<String> values) {
        List<String> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        List<String> parts = new ArrayList<>();
        for (String v : sorted) {
            parts.add(pyRepr(v));
        }
        return "[" + String.join(", ", parts) + "]";
    }
}
