/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Helpers reproducing the Python built-ins ({@code str()}, {@code bool()}, {@code int()},
 * {@code tuple()}) that the audit config parsers apply to free-form JSON values, so that a payload
 * is accepted or rejected exactly as the Python implementation does.
 *
 * @since 2026-12-18
 */
final class PyCoerce {
    private PyCoerce() {
    }

    /**
     * Python {@code str(value)} for JSON-shaped values.
     *
     * @param value any JSON value
     * @return the textual form Python would produce for scalars
     */
    static String str(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        if (value instanceof Float || value instanceof Double) {
            double number = ((Number) value).doubleValue();
            if (Double.isNaN(number)) {
                return "nan";
            }
            if (Double.isInfinite(number)) {
                return number > 0 ? "inf" : "-inf";
            }
        }
        return String.valueOf(value);
    }

    /**
     * Python truthiness ({@code bool(value)}).
     *
     * @param value any JSON value
     * @return the Python truth value
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code int(value)}: truncates floats, parses base-10 strings (surrounding whitespace
     * and underscores between digits allowed), maps booleans to 0/1.
     *
     * @param value any JSON value
     * @return the integer value
     * @throws IllegalArgumentException where Python raises TypeError or ValueError
     */
    static int toInt(Object value) {
        if (value == null) {
            throw new IllegalArgumentException(
                "int() argument must be a string, a bytes-like object or a real number, not 'NoneType'");
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if (Double.isNaN(number) || Double.isInfinite(number)) {
                throw new IllegalArgumentException("cannot convert float " + str(value) + " to integer");
            }
            return new BigDecimal(value.toString()).intValue();
        }
        if (value instanceof CharSequence) {
            String text = value.toString().strip();
            if (!text.matches("[+-]?\\d+(_\\d+)*")) {
                throw new IllegalArgumentException("invalid literal for int() with base 10: '" + value + "'");
            }
            return Integer.parseInt(text.replace("_", "").replaceFirst("^\\+", ""));
        }
        throw new IllegalArgumentException("int() argument must be a string, a bytes-like object or a real number, "
            + "not '" + value.getClass().getSimpleName() + "'");
    }

    /**
     * Python {@code tuple(value)} followed by {@code str()} of each item: collections keep their
     * order, strings split into characters, maps iterate their keys.
     *
     * @param value an iterable JSON value
     * @return the items as strings
     * @throws IllegalArgumentException when Python would raise TypeError (value not iterable)
     */
    static List<String> iterateAsStrings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Collection) {
            for (Object item : (Collection<?>) value) {
                out.add(item instanceof String ? (String) item : str(item));
            }
            return out;
        }
        if (value instanceof Object[]) {
            for (Object item : (Object[]) value) {
                out.add(item instanceof String ? (String) item : str(item));
            }
            return out;
        }
        if (value instanceof CharSequence) {
            value.toString().codePoints().forEach(cp -> out.add(new String(Character.toChars(cp))));
            return out;
        }
        if (value instanceof Map) {
            for (Object key : ((Map<?, ?>) value).keySet()) {
                out.add(key instanceof String ? (String) key : str(key));
            }
            return out;
        }
        String typeName = value == null ? "NoneType" : value.getClass().getSimpleName();
        throw new IllegalArgumentException("'" + typeName + "' object is not iterable");
    }
}
