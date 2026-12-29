/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * JSON column codec with Python {@code json.dumps} output.
 *
 * <p>SQLAlchemy's {@code JSON} type serialises values with {@code json.dumps(value)} (default separators
 * {@code ", "} / {@code ": "}, {@code ensure_ascii=True}, insertion order kept) and parses them with
 * {@code json.loads}. Writing the exact same text keeps SQLite/PostgreSQL JSON columns byte-identical between the
 * Python and Java services sharing one database. Values that are not JSON-native (records, POJOs, java.time) are
 * first converted with Jackson.
 *
 * @since 2026-12-18
 */
public final class JsonColumnCodec {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final double REPR_PLAIN_MIN = 1e-4;
    private static final double REPR_PLAIN_MAX = 1e16;

    private JsonColumnCodec() {
    }

    /**
     * Shared Jackson mapper used for parsing JSON columns.
     *
     * @return the mapper
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * Python {@code json.dumps(value)}.
     *
     * @param value JSON-compatible value (Map/List/String/Number/Boolean/null) or a Jackson-convertible object
     * @return JSON text
     */
    public static String dumps(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    /**
     * Python {@code json.loads(text)} into the Jackson object model (LinkedHashMap / ArrayList / String /
     * Integer / Long / BigInteger / Double / Boolean / null).
     *
     * @param text JSON text
     * @return parsed value
     * @throws IllegalArgumentException when the text is not valid JSON
     */
    public static Object loads(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("invalid JSON column value", e);
        }
    }

    private static void write(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append((Boolean) value ? "true" : "false");
        } else if (value instanceof CharSequence) {
            writeString(out, value.toString());
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger) {
            out.append(value);
        } else if (value instanceof BigDecimal) {
            out.append(((BigDecimal) value).toPlainString());
        } else if (value instanceof Number) {
            out.append(floatText(((Number) value).doubleValue()));
        } else if (value instanceof Map) {
            writeMap(out, (Map<?, ?>) value);
        } else if (value instanceof Collection) {
            writeList(out, ((Collection<?>) value).iterator());
        } else if (value instanceof Object[]) {
            writeList(out, java.util.Arrays.asList((Object[]) value).iterator());
        } else {
            write(out, MAPPER.convertValue(value, Object.class));
        }
    }

    private static void writeMap(StringBuilder out, Map<?, ?> map) {
        out.append('{');
        Iterator<? extends Map.Entry<?, ?>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<?, ?> entry = it.next();
            Object key = entry.getKey();
            String keyText;
            if (key instanceof Boolean) {
                keyText = (Boolean) key ? "true" : "false";
            } else if (key == null) {
                keyText = "null";
            } else {
                keyText = String.valueOf(key);
            }
            writeString(out, keyText);
            out.append(": ");
            write(out, entry.getValue());
            if (it.hasNext()) {
                out.append(", ");
            }
        }
        out.append('}');
    }

    private static void writeList(StringBuilder out, Iterator<?> it) {
        out.append('[');
        while (it.hasNext()) {
            write(out, it.next());
            if (it.hasNext()) {
                out.append(", ");
            }
        }
        out.append(']');
    }

    private static void writeString(StringBuilder out, String text) {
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
                    if (c < 0x20 || c > 0x7e) {
                        // ensure_ascii=True: every non-ASCII UTF-16 unit is escaped (surrogate pairs stay pairs).
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }

    private static String floatText(double d) {
        if (Double.isNaN(d)) {
            return "NaN";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "Infinity" : "-Infinity";
        }
        double abs = Math.abs(d);
        if (abs == 0.0d || (abs >= REPR_PLAIN_MIN && abs < REPR_PLAIN_MAX)) {
            if (d == 0.0d) {
                return 1.0d / d < 0 ? "-0.0" : "0.0";
            }
            String plain = new BigDecimal(Double.toString(d)).toPlainString();
            return plain.indexOf('.') < 0 ? plain + ".0" : plain;
        }
        String java = Double.toString(d);
        int e = java.indexOf('E');
        String mantissa = java.substring(0, e);
        if (mantissa.endsWith(".0")) {
            mantissa = mantissa.substring(0, mantissa.length() - 2);
        }
        int exp = Integer.parseInt(java.substring(e + 1));
        return mantissa + "e" + (exp < 0 ? "-" : "+") + String.format(Locale.ROOT, "%02d", Math.abs(exp));
    }
}
