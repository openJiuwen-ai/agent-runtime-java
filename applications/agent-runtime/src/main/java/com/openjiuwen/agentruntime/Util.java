/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

/**
 * Port of agent_runtime/util.py.
 *
 * <p>Shared small helpers of agent-runtime (time / fingerprint / bytes decoding). scope_id is no longer derived
 * here - config_sync delivers it in full (see session_manager/routing.py).
 *
 * @since 2026-12-18
 */
public final class Util {
    private static final ObjectMapper NODE_MAPPER = new ObjectMapper();

    private static final Pattern PY_INT = Pattern.compile("[+-]?\\d+(_\\d+)*");

    private static final int FINGERPRINT_LENGTH = 16;

    private static final int MAX_FLOAT_DIGITS = 17;

    /** Python repr switches to scientific notation below this decimal exponent. */
    private static final int REPR_MIN_FIXED_EXP = -4;

    /** Python repr switches to scientific notation from this decimal exponent on. */
    private static final int REPR_MAX_FIXED_EXP = 16;

    /** Python {@code datetime.fromisoformat}: date, optional time, optional UTC offset. */
    private static final DateTimeFormatter ISO_PARSER = new DateTimeFormatterBuilder()
        .append(DateTimeFormatter.ISO_LOCAL_DATE)
        .optionalStart()
        .appendLiteral('T')
        .append(DateTimeFormatter.ISO_LOCAL_TIME)
        .optionalStart()
        .appendOffset("+HH:MM:ss", "+00:00")
        .optionalEnd()
        .optionalStart()
        .appendOffset("+HHMMss", "+0000")
        .optionalEnd()
        .optionalEnd()
        .toFormatter();

    private Util() {
    }

    /**
     * Current Unix timestamp in seconds. Times inside Redis keys are always integer seconds.
     *
     * @return epoch seconds
     */
    public static long nowTs() {
        return nowTs(Clock.systemUTC());
    }

    /**
     * {@link #nowTs()} on an injected clock.
     *
     * @param clock clock
     * @return epoch seconds
     */
    public static long nowTs(Clock clock) {
        return clock.millis() / 1000L;
    }

    /**
     * Current UTC time (naive). DB {@code datetime} columns and expiry checks use this shape throughout.
     *
     * @return naive UTC time with microsecond precision
     */
    public static LocalDateTime utcNow() {
        return utcNow(Clock.systemUTC());
    }

    /**
     * {@link #utcNow()} on an injected clock.
     *
     * @param clock clock
     * @return naive UTC time with microsecond precision
     */
    public static LocalDateTime utcNow(Clock clock) {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Any datetime to naive UTC (an already naive value is returned unchanged).
     *
     * @param value naive datetime
     * @return the same value
     */
    public static LocalDateTime asUtcNaive(LocalDateTime value) {
        return value;
    }

    /**
     * Aware datetime to naive UTC.
     *
     * @param value aware datetime
     * @return naive UTC datetime
     */
    public static LocalDateTime asUtcNaive(OffsetDateTime value) {
        return value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /**
     * Aware datetime to naive UTC.
     *
     * @param value aware datetime
     * @return naive UTC datetime
     */
    public static LocalDateTime asUtcNaive(ZonedDateTime value) {
        return asUtcNaive(value.toOffsetDateTime());
    }

    /**
     * Instant to naive UTC.
     *
     * @param value instant
     * @return naive UTC datetime
     */
    public static LocalDateTime asUtcNaive(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    /**
     * Wire/DB time value to naive UTC datetime, field name {@code datetime}.
     *
     * @param value value
     * @return the datetime, empty for {@code null} / empty string
     * @throws IllegalArgumentException for other types or an invalid string
     * @see #parseDatetime(Object, String)
     */
    public static Optional<LocalDateTime> parseDatetime(Object value) {
        return parseDatetime(value, "datetime");
    }

    /**
     * Wire/DB time value to naive UTC datetime.
     *
     * <p>{@code null} / empty string to empty; a datetime or an ISO-8601 string is parsed; any other type or an
     * invalid string raises {@link IllegalArgumentException} (Python {@code ValueError}; callers map it to a
     * business error as needed).
     *
     * @param value value
     * @param field field name used in the error message
     * @return the datetime, empty for {@code null} / empty string
     * @throws IllegalArgumentException for other types or an invalid string
     */
    public static Optional<LocalDateTime> parseDatetime(Object value, String field) {
        if (value == null || "".equals(value)) {
            return Optional.empty();
        }
        if (value instanceof LocalDateTime) {
            return Optional.of((LocalDateTime) value);
        }
        if (value instanceof OffsetDateTime) {
            return Optional.of(asUtcNaive((OffsetDateTime) value));
        }
        if (value instanceof ZonedDateTime) {
            return Optional.of(asUtcNaive((ZonedDateTime) value));
        }
        if (value instanceof Timestamp) {
            return Optional.of(((Timestamp) value).toLocalDateTime());
        }
        if (value instanceof String) {
            String text = (String) value;
            try {
                return Optional.of(parseIso(text.replace("Z", "+00:00")));
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException(
                    field + " must be an ISO-8601 datetime, got " + PyCompat.repr(text), ex);
            }
        }
        throw new IllegalArgumentException(
            field + " must be an ISO-8601 datetime or null, got " + PyCompat.repr(value));
    }

    private static LocalDateTime parseIso(String text) {
        // Python 3.11 fromisoformat accepts any single separator character between date and time; ' ' and 'T'
        // are the ones that occur on the wire.
        String normalized = text;
        if (normalized.length() > 10 && normalized.charAt(10) == ' ') {
            normalized = normalized.substring(0, 10) + 'T' + normalized.substring(11);
        }
        TemporalAccessor parsed = ISO_PARSER.parse(normalized);
        LocalDate date = LocalDate.from(parsed);
        if (!parsed.isSupported(ChronoField.HOUR_OF_DAY)) {
            return date.atStartOfDay();
        }
        LocalDateTime local = LocalDateTime.of(date, LocalTime.from(parsed));
        if (parsed.isSupported(ChronoField.OFFSET_SECONDS)) {
            ZoneOffset offset = ZoneOffset.ofTotalSeconds(parsed.get(ChronoField.OFFSET_SECONDS));
            return asUtcNaive(OffsetDateTime.of(local, offset));
        }
        return local;
    }

    /**
     * Whether an identifier contains {@code {} or {@code }} and therefore must not enter a Redis key name.
     *
     * <p>The hash tag of a key prefix (such as {@code {session_manager}:}) picks the slot by the <b>first</b>
     * pair of braces: an external identifier (scope_id/session_id etc.) carrying its own {@code }} would cut the
     * tag short and throw that identifier's keys into another slot, so multi-key Lua fails with a cross-slot
     * error under Redis Cluster. Entry points (orchestrator route/touch, config_store row parsing) reject such
     * values with this check.
     *
     * @param value identifier
     * @return true when unsafe
     */
    public static boolean keyUnsafe(Object value) {
        String text = s(value);
        return text.indexOf('{') >= 0 || text.indexOf('}') >= 0;
    }

    /**
     * Deterministic hash fingerprint of dict fields (used by deploy_ver): drop {@code null} values, serialize as
     * canonical JSON with sorted keys, then md5.
     *
     * <p><b>Nested dicts (such as agent_env) must be key-order independent</b> - reading back a DB JSON column
     * reorders keys, and a key-order sensitive repr made the same template yield different deploy_ver values
     * (2026-08-26 real environment: the want_ver passed by SM never equalled the pooled pod version, so warm pod
     * reuse was skipped). The serialization is byte-identical to Python
     * {@code json.dumps(sort_keys=True, ensure_ascii=False, default=str)}, so hashes written by the Python service
     * stay equal.
     *
     * @param fields fields
     * @return the first 16 hex characters of the md5 digest
     */
    public static String fingerprint(Map<String, ?> fields) {
        StringBuilder canonical = new StringBuilder();
        List<Map.Entry<String, ?>> entries = new ArrayList<>();
        for (Map.Entry<String, ?> entry : fields.entrySet()) {
            if (entry.getValue() != null) {
                entries.add(entry);
            }
        }
        writeSortedObject(canonical, entries);
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] digest = md5.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, FINGERPRINT_LENGTH);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("MD5 not available", ex);
        }
    }

    /**
     * Normalizes a Redis reply to a string (the real client returns bytes, fakes may return str).
     *
     * @param value reply value
     * @return {@code ""} for {@code null}, UTF-8 decoded bytes (invalid sequences replaced), otherwise the Python
     *     {@code str()} of the value
     */
    public static String s(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof byte[]) {
            return new String((byte[]) value, StandardCharsets.UTF_8);
        }
        if (value instanceof String) {
            return (String) value;
        }
        return PyCompat.str(value);
    }

    /**
     * Safe int conversion of a Redis numeric field with default 0.
     *
     * @param value value
     * @return the value, or 0 on {@code null}/empty/invalid
     */
    public static int toInt(Object value) {
        return toInt(value, 0);
    }

    /**
     * Safe int conversion of a Redis numeric field ({@code null}/empty/invalid fall back to the default).
     *
     * <p>Values outside the Java int range also fall back to the default (Python ints are unbounded); use
     * {@link #toLong(Object, long)} for wide values such as millisecond timestamps.
     *
     * @param value value
     * @param defaultValue fallback
     * @return the value
     */
    public static int toInt(Object value, int defaultValue) {
        Optional<BigInteger> parsed = parsePyInt(s(value));
        if (parsed.isEmpty() || parsed.get().bitLength() >= Integer.SIZE) {
            return defaultValue;
        }
        return parsed.get().intValue();
    }

    /**
     * Same as {@link #toInt(Object, int)} with a long result.
     *
     * @param value value
     * @param defaultValue fallback
     * @return the value
     */
    public static long toLong(Object value, long defaultValue) {
        Optional<BigInteger> parsed = parsePyInt(s(value));
        if (parsed.isEmpty() || parsed.get().bitLength() >= Long.SIZE) {
            return defaultValue;
        }
        return parsed.get().longValue();
    }

    private static Optional<BigInteger> parsePyInt(String text) {
        String stripped = text.strip();
        if (!PY_INT.matcher(stripped).matches()) {
            return Optional.empty();
        }
        return Optional.of(new BigInteger(stripped.replace("_", "")));
    }

    // ------------------------------------------------------------------ canonical JSON (Python json.dumps)

    private static void writeJson(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append((Boolean) value ? "true" : "false");
        } else if (value instanceof CharSequence) {
            quote(out, value.toString());
        } else if (value instanceof Double) {
            out.append(floatRepr((Double) value));
        } else if (value instanceof Float) {
            out.append(floatRepr(Double.parseDouble(value.toString())));
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short
            || value instanceof Byte || value instanceof BigInteger) {
            out.append(value.toString());
        } else if (value instanceof Map) {
            List<Map.Entry<String, ?>> entries = new ArrayList<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                entries.add(Map.entry(keyText(entry.getKey()), new Holder(entry.getValue())));
            }
            writeSortedObject(out, entries);
        } else if (value instanceof Holder) {
            writeJson(out, ((Holder) value).value);
        } else if (value instanceof Collection) {
            writeArray(out, (Collection<?>) value);
        } else if (value instanceof Object[]) {
            writeArray(out, Arrays.asList((Object[]) value));
        } else if (value instanceof JsonNode) {
            writeJson(out, NODE_MAPPER.convertValue(value, Object.class));
        } else {
            // Python default=str
            quote(out, pyDefaultStr(value));
        }
    }

    private static void writeSortedObject(StringBuilder out, List<Map.Entry<String, ?>> entries) {
        if (entries.isEmpty()) {
            out.append("{}");
            return;
        }
        List<Map.Entry<String, ?>> sorted = new ArrayList<>(entries);
        sorted.sort((a, b) -> compareCodePoints(a.getKey(), b.getKey()));
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, ?> entry : sorted) {
            if (!first) {
                out.append(", ");
            }
            first = false;
            quote(out, entry.getKey());
            out.append(": ");
            writeJson(out, entry.getValue());
        }
        out.append('}');
    }

    private static void writeArray(StringBuilder out, Collection<?> items) {
        if (items.isEmpty()) {
            out.append("[]");
            return;
        }
        out.append('[');
        boolean first = true;
        for (Object item : items) {
            if (!first) {
                out.append(", ");
            }
            first = false;
            writeJson(out, item);
        }
        out.append(']');
    }

    /** Wraps a nested value so a null map value is serialized as {@code null} (only top-level nulls drop). */
    private static final class Holder {
        private final Object value;

        Holder(Object value) {
            this.value = value;
        }
    }

    private static String keyText(Object key) {
        if (key == null) {
            return "null";
        }
        if (key instanceof Boolean) {
            return (Boolean) key ? "true" : "false";
        }
        if (key instanceof Double || key instanceof Float) {
            return floatRepr(((Number) key).doubleValue());
        }
        return key.toString();
    }

    private static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** Python json string escaping with {@code ensure_ascii=False}. */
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

    /**
     * Python {@code float.__repr__} (shortest round-trip digits; fixed notation for decimal exponents -4..15,
     * scientific otherwise), with the JSON spellings of non-finite values.
     *
     * @param value value
     * @return the text
     */
    static String floatRepr(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "Infinity" : "-Infinity";
        }
        if (value == 0.0) {
            return 1.0 / value < 0 ? "-0.0" : "0.0";
        }
        BigDecimal exact = new BigDecimal(value);
        BigDecimal shortest = exact;
        for (int digits = 1; digits <= MAX_FLOAT_DIGITS; digits++) {
            BigDecimal candidate = exact.round(new MathContext(digits, RoundingMode.HALF_EVEN));
            if (candidate.doubleValue() == value) {
                shortest = candidate;
                break;
            }
        }
        shortest = shortest.stripTrailingZeros();
        String sign = shortest.signum() < 0 ? "-" : "";
        BigDecimal magnitude = shortest.abs();
        String digits = magnitude.unscaledValue().toString();
        int exp10 = digits.length() - 1 - magnitude.scale();
        if (exp10 >= REPR_MIN_FIXED_EXP && exp10 < REPR_MAX_FIXED_EXP) {
            String plain = magnitude.toPlainString();
            return sign + (plain.indexOf('.') >= 0 ? plain : plain + ".0");
        }
        String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
        String exponent = String.format(Locale.ROOT, "%02d", Math.abs(exp10));
        return sign + mantissa + "e" + (exp10 < 0 ? "-" : "+") + exponent;
    }

    /** Python {@code str(value)} for the non-JSON types that reach {@code default=str}. */
    private static String pyDefaultStr(Object value) {
        if (value instanceof LocalDateTime) {
            LocalDateTime dt = (LocalDateTime) value;
            return dt.toLocalDate() + " " + pyTime(dt.toLocalTime());
        }
        if (value instanceof OffsetDateTime) {
            OffsetDateTime dt = (OffsetDateTime) value;
            String offset = dt.getOffset().getId();
            return dt.toLocalDate() + " " + pyTime(dt.toLocalTime()) + ("Z".equals(offset) ? "+00:00" : offset);
        }
        if (value instanceof Timestamp) {
            return pyDefaultStr(((Timestamp) value).toLocalDateTime());
        }
        if (value instanceof BigDecimal) {
            return value.toString();
        }
        return String.valueOf(value);
    }

    private static String pyTime(LocalTime time) {
        String base = String.format(Locale.ROOT, "%02d:%02d:%02d", time.getHour(), time.getMinute(), time.getSecond());
        int micros = time.getNano() / 1000;
        return micros == 0 ? base : base + String.format(Locale.ROOT, ".%06d", micros);
    }
}
