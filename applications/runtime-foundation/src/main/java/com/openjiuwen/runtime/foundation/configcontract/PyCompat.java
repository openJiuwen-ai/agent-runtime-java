/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python value semantics used by the config-contract validators.
 *
 * <p>The Python source validates JSON payloads with {@code isinstance} checks, truthiness ({@code x or default})
 * and formats error messages with {@code {value!r}}. The wire contract (error messages shown to the manager UI)
 * depends on those exact renderings, so this helper reproduces them for the Jackson object model
 * ({@code Map}, {@code List}, {@code String}, {@code Integer}/{@code Long}/{@code BigInteger}, {@code Double},
 * {@code Boolean}, {@code null}).
 *
 * @since 2026-12-18
 */
public final class PyCompat {
    private static final Pattern PY_INT_LITERAL =
            Pattern.compile("[+-]?\\d+(_\\d+)*", Pattern.UNICODE_CHARACTER_CLASS);
    private static final BigInteger INT_MIN = BigInteger.valueOf(Integer.MIN_VALUE);
    private static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);
    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final double REPR_PLAIN_MIN = 1e-4;
    private static final double REPR_PLAIN_MAX = 1e16;

    private PyCompat() {
    }

    // ------------------------------------------------------------------ isinstance helpers

    /**
     * Python {@code isinstance(value, int) and not isinstance(value, bool)}.
     *
     * @param value any JSON value
     * @return true for integral numbers (never for booleans or floats)
     */
    public static boolean isInt(Object value) {
        return value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger;
    }

    /**
     * Python {@code isinstance(value, str)}.
     *
     * @param value any JSON value
     * @return true for strings
     */
    public static boolean isStr(Object value) {
        return value instanceof String;
    }

    /**
     * Python {@code isinstance(value, dict)}.
     *
     * @param value any JSON value
     * @return true for maps
     */
    public static boolean isDict(Object value) {
        return value instanceof Map;
    }

    /**
     * Python {@code isinstance(value, list)}.
     *
     * @param value any JSON value
     * @return true for lists
     */
    public static boolean isList(Object value) {
        return value instanceof List;
    }

    /**
     * Python {@code isinstance(value, bool)}.
     *
     * @param value any JSON value
     * @return true for booleans
     */
    public static boolean isBool(Object value) {
        return value instanceof Boolean;
    }

    /**
     * Casts a map value to {@code Map<String, Object>} (JSON objects always have string keys).
     *
     * @param value a value for which {@link #isDict(Object)} holds
     * @return the same map, typed
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asDict(Object value) {
        return (Map<String, Object>) value;
    }

    /**
     * Casts a list value to {@code List<Object>}.
     *
     * @param value a value for which {@link #isList(Object)} holds
     * @return the same list, typed
     */
    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object value) {
        return (List<Object>) value;
    }

    // ------------------------------------------------------------------ numbers

    /**
     * Converts an integral number to a {@link BigInteger} for range comparisons.
     *
     * @param value a value for which {@link #isInt(Object)} holds
     * @return the exact integer value
     */
    public static BigInteger bigInt(Object value) {
        if (value instanceof BigInteger) {
            return (BigInteger) value;
        }
        return BigInteger.valueOf(((Number) value).longValue());
    }

    /**
     * Normalises an integral value to the narrowest of {@code Integer}, {@code Long}, {@code BigInteger}, so that
     * canonical maps compare equal regardless of how Jackson parsed the number.
     *
     * @param value a value for which {@link #isInt(Object)} holds
     * @return the normalised number
     */
    public static Number normalizeInt(Object value) {
        BigInteger big = bigInt(value);
        if (big.compareTo(INT_MIN) >= 0 && big.compareTo(INT_MAX) <= 0) {
            return big.intValue();
        }
        if (big.compareTo(LONG_MIN) >= 0 && big.compareTo(LONG_MAX) <= 0) {
            return big.longValue();
        }
        return big;
    }

    /**
     * Python {@code int(value)} for {@code int}, {@code float} and {@code str} inputs.
     *
     * @param value an int, float or string
     * @return the converted integer, or empty when Python would raise {@code ValueError}
     */
    public static Optional<Number> pyIntConvert(Object value) {
        if (isInt(value)) {
            return Optional.of(normalizeInt(value));
        }
        if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return Optional.empty();
            }
            return Optional.of(normalizeInt(new BigDecimal(d).toBigInteger()));
        }
        if (value instanceof String) {
            String text = ((String) value).strip();
            if (!PY_INT_LITERAL.matcher(text).matches()) {
                return Optional.empty();
            }
            return Optional.of(normalizeInt(new BigInteger(text.replace("_", ""))));
        }
        return Optional.empty();
    }

    /**
     * Python numeric equality ({@code value == other}) for JSON numbers, treating booleans as 0/1.
     *
     * @param value any JSON value
     * @param other an integer to compare against
     * @return true when Python would consider both equal
     */
    public static boolean numericEquals(Object value, long other) {
        if (value instanceof Boolean) {
            return ((Boolean) value ? 1L : 0L) == other;
        }
        if (isInt(value)) {
            return bigInt(value).equals(BigInteger.valueOf(other));
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() == (double) other;
        }
        return false;
    }

    // ------------------------------------------------------------------ truthiness / length

    /**
     * Python truthiness: {@code None}, {@code False}, zero, empty string/list/dict are falsy.
     *
     * @param value any JSON value
     * @return Python {@code bool(value)}
     */
    public static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (isInt(value)) {
            return bigInt(value).signum() != 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        return true;
    }

    /**
     * Python {@code value or fallback}.
     *
     * @param value the left operand
     * @param fallback the right operand
     * @return value when truthy, otherwise fallback
     */
    public static Object or(Object value, Object fallback) {
        return truthy(value) ? value : fallback;
    }

    /**
     * Python {@code len(text)} (code points, not UTF-16 units).
     *
     * @param text a string
     * @return number of code points
     */
    public static int len(String text) {
        return text.codePointCount(0, text.length());
    }

    /**
     * Python {@code not text.strip()} check helper.
     *
     * @param text a string
     * @return true when the string is empty after stripping whitespace
     */
    public static boolean isBlank(String text) {
        return text.strip().isEmpty();
    }

    /**
     * Python {@code re.match}: anchored at the start, not at the end (patterns carry their own {@code $}).
     *
     * @param pattern compiled pattern (compile with {@link Pattern#UNIX_LINES} to mirror Python's {@code $})
     * @param text input
     * @return true when the pattern matches at the beginning of the text
     */
    public static boolean reMatch(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.lookingAt();
    }

    // ------------------------------------------------------------------ sorted / sets

    /**
     * Python {@code sorted(strings)} rendered later with {@link #repr(Object)}.
     *
     * @param values string-like values
     * @return the values as strings, sorted and de-duplicated (callers pass sets)
     */
    public static List<String> sortedStrings(Collection<?> values) {
        TreeSet<String> sorted = new TreeSet<>();
        for (Object value : values) {
            sorted.add(String.valueOf(value));
        }
        return new ArrayList<>(sorted);
    }

    /**
     * Python {@code set(item) - allowed}: keys of {@code item} that are not in {@code allowed}.
     *
     * @param item a JSON object
     * @param allowed the allowed key set
     * @return the unknown keys, sorted
     */
    public static List<String> unknownKeys(Map<?, ?> item, Collection<String> allowed) {
        TreeSet<String> unknown = new TreeSet<>();
        for (Object key : item.keySet()) {
            String name = String.valueOf(key);
            if (!allowed.contains(name)) {
                unknown.add(name);
            }
        }
        return new ArrayList<>(unknown);
    }

    /**
     * Python {@code sorted(allowed)} of a key set, as a list of strings.
     *
     * @param allowed key set
     * @return sorted copy
     */
    public static List<String> sorted(Collection<String> allowed) {
        return new ArrayList<>(new TreeSet<>(allowed));
    }

    /**
     * Shallow copy of a map into a mutable, insertion-ordered map (Python {@code dict(x)}).
     *
     * @param source source map
     * @return a mutable copy
     */
    public static Map<String, Object> dictCopy(Map<String, ?> source) {
        return new LinkedHashMap<>(source);
    }

    // ------------------------------------------------------------------ str / repr

    /**
     * Python {@code str(value)}.
     *
     * @param value any JSON value
     * @return the Python string conversion
     */
    public static String str(Object value) {
        if (value instanceof String) {
            return (String) value;
        }
        return repr(value);
    }

    /**
     * Python {@code repr(value)} for the JSON object model.
     *
     * @param value any JSON value
     * @return the Python representation, e.g. {@code 'abc'}, {@code None}, {@code ['a', 1]}, {@code {'k': True}}
     */
    public static String repr(Object value) {
        StringBuilder out = new StringBuilder();
        appendRepr(out, value);
        return out.toString();
    }

    private static void appendRepr(StringBuilder out, Object value) {
        if (value == null) {
            out.append("None");
        } else if (value instanceof Boolean) {
            out.append((Boolean) value ? "True" : "False");
        } else if (value instanceof String) {
            appendStringRepr(out, (String) value);
        } else if (isInt(value)) {
            out.append(bigInt(value).toString());
        } else if (value instanceof Number) {
            out.append(floatRepr(((Number) value).doubleValue()));
        } else if (value instanceof Map) {
            appendMapRepr(out, (Map<?, ?>) value);
        } else if (value instanceof Collection) {
            appendListRepr(out, (Collection<?>) value);
        } else if (value instanceof Object[]) {
            appendListRepr(out, java.util.Arrays.asList((Object[]) value));
        } else {
            out.append(value);
        }
    }

    private static void appendMapRepr(StringBuilder out, Map<?, ?> map) {
        out.append('{');
        Iterator<? extends Map.Entry<?, ?>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<?, ?> entry = it.next();
            appendRepr(out, entry.getKey());
            out.append(": ");
            appendRepr(out, entry.getValue());
            if (it.hasNext()) {
                out.append(", ");
            }
        }
        out.append('}');
    }

    private static void appendListRepr(StringBuilder out, Collection<?> list) {
        out.append('[');
        Iterator<?> it = list.iterator();
        while (it.hasNext()) {
            appendRepr(out, it.next());
            if (it.hasNext()) {
                out.append(", ");
            }
        }
        out.append(']');
    }

    private static void appendStringRepr(StringBuilder out, String text) {
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        out.append(quote);
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            appendEscapedCodePoint(out, cp, quote);
        }
        out.append(quote);
    }

    private static void appendEscapedCodePoint(StringBuilder out, int cp, char quote) {
        if (cp == quote || cp == '\\') {
            out.append('\\').appendCodePoint(cp);
        } else if (cp == '\n') {
            out.append("\\n");
        } else if (cp == '\r') {
            out.append("\\r");
        } else if (cp == '\t') {
            out.append("\\t");
        } else if (cp < 0x20 || cp == 0x7f) {
            out.append(String.format(Locale.ROOT, "\\x%02x", cp));
        } else if (cp >= 0x80 && !isPrintable(cp)) {
            if (cp <= 0xff) {
                out.append(String.format(Locale.ROOT, "\\x%02x", cp));
            } else if (cp <= 0xffff) {
                out.append(String.format(Locale.ROOT, "\\u%04x", cp));
            } else {
                out.append(String.format(Locale.ROOT, "\\U%08x", cp));
            }
        } else {
            out.appendCodePoint(cp);
        }
    }

    private static boolean isPrintable(int cp) {
        int type = Character.getType(cp);
        return type != Character.CONTROL && type != Character.FORMAT && type != Character.SURROGATE
                && type != Character.PRIVATE_USE && type != Character.UNASSIGNED
                && type != Character.LINE_SEPARATOR && type != Character.PARAGRAPH_SEPARATOR
                && (type != Character.SPACE_SEPARATOR || cp == ' ');
    }

    private static String floatRepr(double d) {
        if (Double.isNaN(d)) {
            return "nan";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "inf" : "-inf";
        }
        double abs = Math.abs(d);
        if (abs == 0.0d || (abs >= REPR_PLAIN_MIN && abs < REPR_PLAIN_MAX)) {
            String plain = new BigDecimal(Double.toString(d)).toPlainString();
            if (plain.indexOf('.') < 0) {
                plain = plain + ".0";
            }
            if (d == 0.0d && 1.0d / d < 0) {
                return "-0.0";
            }
            return plain;
        }
        String java = Double.toString(d);
        int e = java.indexOf('E');
        String mantissa = java.substring(0, e);
        if (mantissa.endsWith(".0")) {
            mantissa = mantissa.substring(0, mantissa.length() - 2);
        }
        int exp = Integer.parseInt(java.substring(e + 1));
        String expText = String.format(Locale.ROOT, "%02d", Math.abs(exp));
        return mantissa + "e" + (exp < 0 ? "-" : "+") + expText;
    }
}
