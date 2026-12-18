/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Port of manager_server/infrastructure/match_expr.py.
 *
 * <p>Python built-in semantics (``str()``, ``repr()``, ``int()``, ``float()``, ``json.dumps``,
 * float formatting) that {@code match_expr.py}, {@code template_ref.py} and {@code k8s_inventory.py}
 * rely on. Kept in one place so the ports stay byte-compatible with the Python output.
 *
 * @since 2026-12-18
 */
final class PyCompat {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .build();

    private static final Pattern PY_INT = Pattern.compile("[+-]?\\d(?:_?\\d)*");

    private static final Pattern PY_FLOAT = Pattern.compile(
            "[+-]?(?:(?:\\d(?:_?\\d)*)?\\.\\d(?:_?\\d)*|\\d(?:_?\\d)*\\.?)(?:[eE][+-]?\\d(?:_?\\d)*)?");

    private static final Pattern PY_FLOAT_SPECIAL = Pattern.compile("(?i)[+-]?(?:inf|infinity|nan)");

    private PyCompat() {
    }

    /**
     * Converts a Jackson tree into plain Java values (Map / List / String / Number / Boolean / null).
     *
     * @param value any value
     * @return the same value, or the plain equivalent of a {@link JsonNode}
     */
    static Object plain(Object value) {
        Object out = value;
        if (value instanceof JsonNode node) {
            out = node.isNull() || node.isMissingNode() ? null : MAPPER.convertValue(node, Object.class);
        }
        return out;
    }

    /**
     * Python {@code str(value)}.
     *
     * @param value any value
     * @return the Python string form
     */
    static String str(Object value) {
        Object v = plain(value);
        if (v instanceof String s) {
            return s;
        }
        return repr(v);
    }

    /**
     * Python {@code repr(value)} for JSON-shaped values.
     *
     * @param value any value
     * @return the Python repr form
     */
    static String repr(Object value) {
        Object v = plain(value);
        if (v == null) {
            return "None";
        }
        if (v instanceof String s) {
            return reprString(s);
        }
        if (v instanceof Boolean b) {
            return b ? "True" : "False";
        }
        if (v instanceof Double || v instanceof Float) {
            return floatRepr(((Number) v).doubleValue());
        }
        if (v instanceof Number) {
            return v.toString();
        }
        if (v instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(repr(e.getKey())).append(": ").append(repr(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (v instanceof Collection<?> items) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : items) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(repr(item));
            }
            return sb.append(']').toString();
        }
        return v.toString();
    }

    private static String reprString(String s) {
        char quote = s.indexOf('\'') >= 0 && s.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder sb = new StringBuilder().append(quote);
        s.codePoints().forEach(cp -> {
            if (cp == quote || cp == '\\') {
                sb.append('\\').appendCodePoint(cp);
            } else if (cp == '\n') {
                sb.append("\\n");
            } else if (cp == '\r') {
                sb.append("\\r");
            } else if (cp == '\t') {
                sb.append("\\t");
            } else if (cp < 0x20 || cp == 0x7f) {
                sb.append(String.format("\\x%02x", cp));
            } else {
                sb.appendCodePoint(cp);
            }
        });
        return sb.append(quote).toString();
    }

    /**
     * Python {@code repr(float)}: shortest round-trip digits, scientific outside [1e-4, 1e16).
     *
     * @param d the value
     * @return the Python repr
     */
    static String floatRepr(double d) {
        if (Double.isNaN(d)) {
            return "nan";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "inf" : "-inf";
        }
        String sign = (Double.doubleToRawLongBits(d) < 0) ? "-" : "";
        if (d == 0.0) {
            return sign + "0.0";
        }
        BigDecimal bd = new BigDecimal(Double.toString(Math.abs(d))).stripTrailingZeros();
        String digits = bd.unscaledValue().toString();
        int exp10 = digits.length() - 1 - bd.scale();
        if (exp10 >= -4 && exp10 < 16) {
            String plain = bd.toPlainString();
            if (plain.indexOf('.') < 0) {
                plain = plain + ".0";
            }
            return sign + plain;
        }
        String mantissa = digits.length() > 1 ? digits.charAt(0) + "." + digits.substring(1) : digits;
        int absExp = Math.abs(exp10);
        return sign + mantissa + "e" + (exp10 < 0 ? "-" : "+") + (absExp < 10 ? "0" : "") + absExp;
    }

    /**
     * Python {@code int(text)} for strings; empty result when Python would raise {@code ValueError}.
     *
     * @param text the text
     * @return the parsed integer, empty when invalid
     */
    static Optional<BigInteger> parseInt(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String t = text.strip();
        if (!PY_INT.matcher(t).matches()) {
            return Optional.empty();
        }
        return Optional.of(new BigInteger(t.replace("_", "")));
    }

    /**
     * Python {@code float(text)} for strings; {@code null} when Python would raise {@code ValueError}.
     *
     * @param text the text
     * @return the parsed double, empty when invalid
     */
    static Optional<Double> parseFloat(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String t = text.strip();
        if (PY_FLOAT_SPECIAL.matcher(t).matches()) {
            String lower = t.toLowerCase(Locale.ROOT);
            boolean neg = lower.startsWith("-");
            if (lower.contains("nan")) {
                return Optional.of(Double.NaN);
            }
            return Optional.of(neg ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY);
        }
        if (!PY_FLOAT.matcher(t).matches()) {
            return Optional.empty();
        }
        return Optional.of(Double.parseDouble(t.replace("_", "")));
    }

    /**
     * Python {@code int(value)} for arbitrary JSON values; {@code null} on TypeError / ValueError.
     *
     * @param value the value
     * @return the integer, empty on TypeError / ValueError
     */
    static Optional<BigInteger> toInt(Object value) {
        Object v = plain(value);
        Optional<BigInteger> out = Optional.empty();
        if (v instanceof Boolean b) {
            out = Optional.of(b ? BigInteger.ONE : BigInteger.ZERO);
        } else if (v instanceof BigInteger bi) {
            out = Optional.of(bi);
        } else if (v instanceof BigDecimal bd) {
            out = Optional.of(bd.toBigInteger());
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                out = Optional.of(new BigDecimal(d).toBigInteger());
            }
        } else if (v instanceof Number n) {
            out = Optional.of(BigInteger.valueOf(n.longValue()));
        } else if (v instanceof String s) {
            out = parseInt(s);
        } else {
            out = Optional.empty();
        }
        return out;
    }

    /**
     * Python {@code bool(value)} truthiness for JSON-shaped values.
     *
     * @param value the value
     * @return the truthiness
     */
    static boolean truthy(Object value) {
        Object v = plain(value);
        if (v == null) {
            return false;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof BigDecimal bd) {
            return bd.signum() != 0;
        }
        if (v instanceof BigInteger bi) {
            return bi.signum() != 0;
        }
        if (v instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (v instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (v instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (v instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code f"{value:.{decimals}f}"} (exact binary value, round-half-even).
     *
     * @param value the value
     * @param decimals number of decimals
     * @return the formatted text
     */
    static String fixed(double value, int decimals) {
        return new BigDecimal(value).setScale(decimals, RoundingMode.HALF_EVEN).toPlainString();
    }

    /**
     * Python {@code json.dumps(value, ensure_ascii=False, separators=(",", ":"))}.
     *
     * @param value String / List / Map / Number / Boolean / null
     * @return the JSON text
     */
    static String jsonDumpsCompact(Object value) {
        Object v = plain(value);
        StringBuilder sb = new StringBuilder();
        writeJson(sb, v);
        return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            writeJsonString(sb, s);
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d)) {
                sb.append("NaN");
            } else if (Double.isInfinite(d)) {
                sb.append(d > 0 ? "Infinity" : "-Infinity");
            } else {
                sb.append(floatRepr(d));
            }
        } else if (v instanceof Number) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> map) {
            sb.append('{');
            Iterator<? extends Map.Entry<?, ?>> it = map.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<?, ?> e = it.next();
                writeJsonString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeJson(sb, e.getValue());
                if (it.hasNext()) {
                    sb.append(',');
                }
            }
            sb.append('}');
        } else if (v instanceof Collection<?> items) {
            sb.append('[');
            boolean first = true;
            for (Object item : items) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(sb, item);
            }
            sb.append(']');
        } else {
            writeJsonString(sb, v.toString());
        }
    }

    private static void writeJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /**
     * Parses JSON text into plain Java values, mirroring {@code json.loads}.
     *
     * @param text JSON text
     * @return the parsed value
     * @throws com.fasterxml.jackson.core.JsonProcessingException when the text is not valid JSON
     */
    static Object jsonLoads(String text) throws com.fasterxml.jackson.core.JsonProcessingException {
        return MAPPER.readValue(text, Object.class);
    }

    /**
     * Copies a collection into a new list (helper for Python {@code list(x)}).
     *
     * @param items the items
     * @return a mutable copy
     */
    static List<Object> listOf(Collection<?> items) {
        return new ArrayList<>(items);
    }
}
