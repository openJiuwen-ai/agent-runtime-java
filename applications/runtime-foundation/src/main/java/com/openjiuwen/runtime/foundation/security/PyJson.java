/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Byte-compatible re-implementation of Python {@code json.dumps} (Java-only helper).
 *
 * <p>Profiles, stored certificate envelopes and link tokens are hashed, signed or compared as
 * strings, so the Java port must serialise exactly like CPython: {@code ensure_ascii=True},
 * lower-case {@code \\uXXXX} escapes, configurable separators and optional key sorting.
 *
 * @since 2026-12-18
 */
final class PyJson {
    /** Python default item separator when {@code indent} is {@code None}. */
    static final String ITEM_SEPARATOR = ", ";

    /** Python default key separator. */
    static final String KEY_SEPARATOR = ": ";

    private PyJson() {
    }

    /**
     * {@code json.dumps(value)} with default separators.
     *
     * @param value value made of maps, lists, strings, numbers, booleans and nulls
     * @param sortKeys Python {@code sort_keys}
     * @return JSON text
     */
    static String dumps(Object value, boolean sortKeys) {
        return dumps(value, sortKeys, ITEM_SEPARATOR, KEY_SEPARATOR);
    }

    /**
     * {@code json.dumps(value, sort_keys=..., separators=(item, key))}.
     *
     * @param value value
     * @param sortKeys sort object keys
     * @param itemSeparator separator between items
     * @param keySeparator separator between key and value
     * @return JSON text
     */
    static String dumps(Object value, boolean sortKeys, String itemSeparator, String keySeparator) {
        StringBuilder out = new StringBuilder();
        write(out, value, sortKeys, itemSeparator, keySeparator);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value, boolean sortKeys, String itemSep, String keySep) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value) ? "true" : "false");
        } else if (value instanceof CharSequence) {
            quote(out, value.toString());
        } else if (value instanceof Double || value instanceof Float) {
            out.append(floatRepr(((Number) value).doubleValue()));
        } else if (value instanceof Number) {
            out.append(value.toString());
        } else if (value instanceof Map) {
            writeMap(out, (Map<?, ?>) value, sortKeys, itemSep, keySep);
        } else if (value instanceof Collection) {
            writeList(out, (Collection<?>) value, sortKeys, itemSep, keySep);
        } else if (value instanceof Object[]) {
            writeList(out, java.util.Arrays.asList((Object[]) value), sortKeys, itemSep, keySep);
        } else if (value instanceof Enum) {
            quote(out, value.toString());
        } else {
            throw new IllegalArgumentException(
                    "Object of type " + value.getClass().getSimpleName() + " is not JSON serializable");
        }
    }

    private static void writeMap(StringBuilder out, Map<?, ?> map, boolean sortKeys, String itemSep,
            String keySep) {
        if (map.isEmpty()) {
            out.append("{}");
            return;
        }
        List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
        if (sortKeys) {
            entries.sort((a, b) -> keyText(a.getKey()).compareTo(keyText(b.getKey())));
        }
        out.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> entry : entries) {
            if (!first) {
                out.append(itemSep);
            }
            first = false;
            quote(out, keyText(entry.getKey()));
            out.append(keySep);
            write(out, entry.getValue(), sortKeys, itemSep, keySep);
        }
        out.append('}');
    }

    private static void writeList(StringBuilder out, Collection<?> items, boolean sortKeys, String itemSep,
            String keySep) {
        if (items.isEmpty()) {
            out.append("[]");
            return;
        }
        out.append('[');
        boolean first = true;
        for (Object item : items) {
            if (!first) {
                out.append(itemSep);
            }
            first = false;
            write(out, item, sortKeys, itemSep, keySep);
        }
        out.append(']');
    }

    private static String keyText(Object key) {
        if (key == null) {
            return "null";
        }
        if (key instanceof Boolean) {
            return ((Boolean) key) ? "true" : "false";
        }
        return key.toString();
    }

    private static String floatRepr(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "Infinity" : "-Infinity";
        }
        String text = Double.toString(value);
        int exponent = text.indexOf('E');
        if (exponent < 0) {
            return text;
        }
        String mantissa = text.substring(0, exponent);
        if (mantissa.endsWith(".0")) {
            mantissa = mantissa.substring(0, mantissa.length() - 2);
        }
        String power = text.substring(exponent + 1);
        if (!power.startsWith("-")) {
            power = "+" + power;
        }
        if (power.length() == 2) {
            power = power.charAt(0) + "0" + power.charAt(1);
        }
        return mantissa + "e" + power;
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (c < 0x20 || c > 0x7e && c != 0x7f) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }
}
