/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Port of manager_server/security/frame_signer.py.
 *
 * <p>The {@code json.dumps(..., ensure_ascii=False)} behaviour that {@code canonical_json} and
 * field_crypto.py rely on.
 *
 * <p>Signature input must be byte-identical to what the Python Manager and the Gateway compute, so this
 * writer reproduces CPython's {@code json} encoder: separators, escaping with {@code ensure_ascii=False},
 * {@code sort_keys} by code point, and {@code float.__repr__} for floating-point numbers.
 *
 * @since 2026-12-18
 */
final class PythonJson {
    /** Python default item separator when {@code indent} is {@code None}. */
    static final String DEFAULT_ITEM_SEPARATOR = ", ";

    /** Python default key separator. */
    static final String DEFAULT_KEY_SEPARATOR = ": ";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Comparator<String> CODE_POINT_ORDER = (left, right) -> {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    };

    private PythonJson() {
    }

    /**
     * {@code json.dumps(value, sort_keys=sortKeys, separators=(itemSep, keySep), ensure_ascii=False)}.
     *
     * @param value maps, lists, strings, numbers, booleans, nulls or Jackson nodes
     * @param sortKeys sort object keys by code point
     * @param itemSeparator separator between items
     * @param keySeparator separator between key and value
     * @return JSON text
     * @throws IllegalArgumentException when a value is not JSON serializable (Python TypeError)
     */
    static String dumps(Object value, boolean sortKeys, String itemSeparator, String keySeparator) {
        StringBuilder out = new StringBuilder();
        write(out, value, sortKeys, itemSeparator, keySeparator);
        return out.toString();
    }

    private static void write(StringBuilder out, Object raw, boolean sortKeys, String itemSep, String keySep) {
        Object value = raw instanceof JsonNode ? MAPPER.convertValue(raw, Object.class) : raw;
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value) ? "true" : "false");
        } else if (value instanceof CharSequence || value instanceof Character) {
            quote(out, value.toString());
        } else if (value instanceof Double || value instanceof Float) {
            out.append(floatRepr(((Number) value).doubleValue()));
        } else if (value instanceof BigDecimal) {
            out.append(floatRepr(((BigDecimal) value).doubleValue()));
        } else if (value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger) {
            out.append(value);
        } else if (value instanceof Map) {
            writeMap(out, (Map<?, ?>) value, sortKeys, itemSep, keySep);
        } else if (value instanceof Collection) {
            writeList(out, (Collection<?>) value, sortKeys, itemSep, keySep);
        } else if (value instanceof Object[]) {
            writeList(out, Arrays.asList((Object[]) value), sortKeys, itemSep, keySep);
        } else if (value instanceof Enum) {
            quote(out, value.toString());
        } else {
            throw new IllegalArgumentException(
                    "Object of type " + value.getClass().getSimpleName() + " is not JSON serializable");
        }
    }

    private static void writeMap(StringBuilder out, Map<?, ?> map, boolean sortKeys, String itemSep,
            String keySep) {
        List<Map.Entry<?, ?>> source = new ArrayList<>(map.entrySet());
        if (sortKeys && source.size() > 1) {
            // Python sorts the items by their original keys before converting them to text.
            Comparator<Object> order = keyOrder(source);
            source.sort((left, right) -> order.compare(left.getKey(), right.getKey()));
        }
        List<Map.Entry<String, Object>> entries = new ArrayList<>(source.size());
        for (Map.Entry<?, ?> entry : source) {
            entries.add(Map.entry(keyText(entry.getKey()), new Holder(entry.getValue())));
        }
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> entry : entries) {
            if (!first) {
                out.append(itemSep);
            }
            first = false;
            quote(out, entry.getKey());
            out.append(keySep);
            write(out, ((Holder) entry.getValue()).value, sortKeys, itemSep, keySep);
        }
        out.append('}');
    }

    private static void writeList(StringBuilder out, Collection<?> items, boolean sortKeys, String itemSep,
            String keySep) {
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

    /**
     * Ordering of Python {@code sorted(dct.items())} for the keys of one dict: strings by code point,
     * numbers (and booleans, which are ints in Python) by numeric value. Any other mix raises Python's
     * TypeError.
     */
    private static Comparator<Object> keyOrder(List<Map.Entry<?, ?>> entries) {
        boolean allText = true;
        boolean allNumeric = true;
        for (Map.Entry<?, ?> entry : entries) {
            Object key = entry.getKey();
            allText &= key instanceof CharSequence || key instanceof Enum;
            allNumeric &= key instanceof Number || key instanceof Boolean;
        }
        if (allText) {
            return (left, right) -> CODE_POINT_ORDER.compare(left.toString(), right.toString());
        }
        if (allNumeric) {
            return (left, right) -> numericKey(left).compareTo(numericKey(right));
        }
        throw new IllegalArgumentException("'<' not supported between instances of mixed key types");
    }

    private static BigDecimal numericKey(Object key) {
        if (key instanceof Boolean) {
            return ((Boolean) key) ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (key instanceof BigDecimal) {
            return (BigDecimal) key;
        }
        if (key instanceof BigInteger) {
            return new BigDecimal((BigInteger) key);
        }
        if (key instanceof Double || key instanceof Float) {
            double value = ((Number) key).doubleValue();
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                throw new IllegalArgumentException("NaN or infinite dict keys cannot be ordered: " + value);
            }
            return new BigDecimal(value);
        }
        return BigDecimal.valueOf(((Number) key).longValue());
    }

    private static String keyText(Object key) {
        if (key == null) {
            return "null";
        }
        if (key instanceof Boolean) {
            return ((Boolean) key) ? "true" : "false";
        }
        if (key instanceof Double || key instanceof Float) {
            return floatRepr(((Number) key).doubleValue());
        }
        if (key instanceof CharSequence || key instanceof Number || key instanceof Enum) {
            return key.toString();
        }
        throw new IllegalArgumentException(
                "keys must be str, int, float, bool or None, not " + key.getClass().getSimpleName());
    }

    /**
     * Python {@code float.__repr__}: shortest round-trip digits, fixed notation for exponents in
     * {@code [-4, 16)}, scientific notation ({@code 1e+16}, {@code 1e-05}) otherwise.
     *
     * @param value value
     * @return Python representation
     */
    static String floatRepr(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "Infinity" : "-Infinity";
        }
        if (value == 0.0d) {
            return (1.0d / value) < 0 ? "-0.0" : "0.0";
        }
        BigDecimal decimal = shortestDigits(Math.abs(value));
        String digits = decimal.unscaledValue().toString();
        int exponent = digits.length() - 1 - decimal.scale();
        String sign = value < 0 ? "-" : "";
        if (exponent >= -4 && exponent < 16) {
            String plain = decimal.toPlainString();
            if (plain.indexOf('.') < 0) {
                plain = plain + ".0";
            }
            return sign + plain;
        }
        String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
        String exp = String.format(Locale.ROOT, "%02d", Math.abs(exponent));
        return sign + mantissa + "e" + (exponent < 0 ? "-" : "+") + exp;
    }

    /** Shortest decimal that round-trips to {@code value} (Python repr uses the same rule). */
    private static BigDecimal shortestDigits(double value) {
        BigDecimal exact = new BigDecimal(value);
        for (int precision = 1; precision < 17; precision++) {
            BigDecimal candidate = exact.round(new MathContext(precision, RoundingMode.HALF_EVEN));
            if (candidate.doubleValue() == value) {
                return candidate.stripTrailingZeros();
            }
        }
        return exact.round(new MathContext(17, RoundingMode.HALF_EVEN)).stripTrailingZeros();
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
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }

    /** Wraps a value so that {@code Map.entry} accepts nulls. */
    private static final class Holder {
        private final Object value;

        Holder(Object value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Holder && Objects.equals(((Holder) other).value, value);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(value);
        }
    }
}
