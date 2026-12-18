/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Port of manager_server/schemas/common_schemas.py (module-level constants).
 *
 * <p>The generic {@code ResponseModel} of the same module is ported as {@link ResponseModel}.
 *
 * @since 2026-12-18
 */
public final class CommonSchemas {
    /** Lower bound of a MySQL / SQLAlchemy {@code integer} column (signed INT32). */
    public static final long INT32_MIN = -2_147_483_648L;

    /** Upper bound of a MySQL / SQLAlchemy {@code integer} column (signed INT32). */
    public static final long INT32_MAX = 2_147_483_647L;

    /**
     * Upper bound for workspace quota byte counts: the JS Number safe-integer limit (2^53-1, about 8 PiB).
     * The web console computes "value x unit" with Number; above this value precision is lost or the value is
     * serialized in exponent form and integer parsing fails. Far below the MySQL bigint limit.
     */
    public static final long QUOTA_MAX_BYTES = 9_007_199_254_740_991L;

    private CommonSchemas() {
    }

    /**
     * Jackson deserializer for the pydantic v2 {@code datetime} request fields of this package
     * ({@code expires_at} of the instance access, instance resource and role assignment bodies). It is the only
     * copy: every request model points here.
     *
     * <p>It accepts what pydantic v2 accepts in lax JSON mode. Pydantic delegates to the {@code speedate} parser
     * (pydantic/speedate, code repository, unverified against a tagged release:
     * https://github.com/pydantic/speedate); the rules mirrored here are:
     * <ul>
     *   <li>JSON numbers and numeric strings are Unix timestamps: seconds, or milliseconds when the absolute
     *       value exceeds {@code 2e10}; fractions are kept to the microsecond; the result is UTC;</li>
     *   <li>RFC 3339 / ISO 8601 strings {@code YYYY-MM-DD[sep]HH:MM[:SS[.f+]][offset]}, where {@code sep} is
     *       {@code T}, {@code t}, a space or {@code _}; fraction digits after the sixth are truncated
     *       ({@code microseconds_precision_overflow_behavior="truncate"}); {@code offset} is {@code Z}, {@code z},
     *       {@code ±HH}, {@code ±HHMM} or {@code ±HH:MM} (under 24 h);</li>
     *   <li>a date-only string {@code YYYY-MM-DD} is midnight (lax mode only);</li>
     *   <li>no surrounding whitespace, no trailing characters, years 1..9999 (Python {@code datetime} range).</li>
     * </ul>
     * Naive values become UTC: pydantic keeps them naive, and every Python consumer of these fields
     * ({@code _normalize_expires_at} and friends) then does {@code replace(tzinfo=timezone.utc)}, so the stored
     * value is the same.
     *
     * @since 2026-12-18
     */
    public static final class LenientDateTimeDeserializer extends StdDeserializer<OffsetDateTime> {
        private static final long serialVersionUID = 1L;

        /** speedate {@code MS_WATERSHED}: larger absolute timestamps are milliseconds. */
        private static final BigDecimal MS_WATERSHED = new BigDecimal("2e10");

        private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000L);

        private static final BigDecimal MICROS_PER_SECOND = BigDecimal.valueOf(1_000_000L);

        /** speedate {@code int_parse_bytes}: optional minus, digits. */
        private static final Pattern INT_TIMESTAMP = Pattern.compile("-?[0-9]+");

        /** Rust {@code f64::from_str} for finite decimal values. */
        private static final Pattern FLOAT_TIMESTAMP =
            Pattern.compile("[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?");

        private static final int MAX_FRACTION_DIGITS = 6;

        private static final int SECONDS_PER_DAY = 86_400;

        private static final int MAX_JAVA_OFFSET_SECONDS = 18 * 3600;

        /** Creates the deserializer. */
        public LenientDateTimeDeserializer() {
            super(OffsetDateTime.class);
        }

        @Override
        public OffsetDateTime deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            JsonToken token = parser.currentToken();
            if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
                try {
                    return fromTimestamp(parser.getDecimalValue());
                } catch (DateTimeException ex) {
                    return (OffsetDateTime) ctxt.handleWeirdNumberValue(
                        OffsetDateTime.class, parser.getNumberValue(), "Input should be a valid datetime");
                }
            }
            if (token == JsonToken.VALUE_STRING) {
                String text = parser.getText();
                try {
                    return parse(text);
                } catch (DateTimeException ex) {
                    return (OffsetDateTime) ctxt.handleWeirdStringValue(
                        OffsetDateTime.class, text, "Input should be a valid datetime");
                }
            }
            return (OffsetDateTime) ctxt.handleUnexpectedToken(OffsetDateTime.class, parser);
        }

        /**
         * Parses a string the way pydantic parses a {@code datetime} field in lax mode.
         *
         * @param text input text (not stripped: pydantic does not strip either)
         * @return parsed value (naive input as UTC)
         * @throws DateTimeException when the text is not a datetime pydantic would accept
         */
        public static OffsetDateTime parse(String text) {
            try {
                return parseRfc3339(text);
            } catch (DateTimeException notIso) {
                // speedate falls back to a Unix timestamp when the text is a number.
                if (INT_TIMESTAMP.matcher(text).matches() || FLOAT_TIMESTAMP.matcher(text).matches()) {
                    return fromTimestamp(new BigDecimal(text));
                }
                throw notIso;
            }
        }

        /**
         * Converts a Unix timestamp (seconds, or milliseconds above {@code 2e10}) to a UTC date-time with
         * microsecond precision.
         *
         * @param value timestamp
         * @return UTC date-time
         * @throws DateTimeException when the result is outside the Python {@code datetime} range
         */
        public static OffsetDateTime fromTimestamp(BigDecimal value) {
            BigDecimal seconds = value.abs().compareTo(MS_WATERSHED) > 0 ? value.divide(THOUSAND) : value;
            BigDecimal whole = seconds.setScale(0, RoundingMode.FLOOR);
            long micros = seconds.subtract(whole).multiply(MICROS_PER_SECOND)
                .setScale(0, RoundingMode.HALF_EVEN).longValueExact();
            OffsetDateTime result;
            try {
                result = Instant.ofEpochSecond(whole.longValueExact(), micros * 1_000L).atOffset(ZoneOffset.UTC);
            } catch (ArithmeticException ex) {
                throw new DateTimeException("timestamp out of range", ex);
            }
            checkYear(result.getYear());
            return result;
        }

        private static OffsetDateTime parseRfc3339(String text) {
            LocalDate date = parseDate(text);
            if (text.length() == 10) {
                return date.atStartOfDay().atOffset(ZoneOffset.UTC);
            }
            char sep = text.charAt(10);
            if (sep != 'T' && sep != 't' && sep != ' ' && sep != '_') {
                throw fail(text, "invalid date and time separator");
            }
            Cursor cursor = new Cursor(text, 11);
            int hour = cursor.digits2("hour");
            if (hour > 23) {
                throw fail(text, "hour out of range");
            }
            cursor.expect(':');
            int minute = cursor.digits2("minute");
            if (minute > 59) {
                throw fail(text, "minute out of range");
            }
            int second = 0;
            int micro = 0;
            if (cursor.peek() == ':') {
                cursor.pos++;
                second = cursor.digits2("second");
                if (second > 59) {
                    throw fail(text, "second out of range");
                }
                if (cursor.peek() == '.' || cursor.peek() == ',') {
                    cursor.pos++;
                    micro = cursor.fraction();
                }
            }
            LocalDateTime local = LocalDateTime.of(date, LocalTime.of(hour, minute, second, micro * 1_000));
            int offsetSeconds = 0;
            int tz = cursor.peek();
            if (tz == 'Z' || tz == 'z') {
                cursor.pos++;
            } else if (tz == '+' || tz == '-') {
                cursor.pos++;
                offsetSeconds = cursor.offsetSeconds(tz == '-');
            }
            if (cursor.pos != text.length()) {
                throw fail(text, "unexpected extra characters at the end of the input");
            }
            if (Math.abs(offsetSeconds) > MAX_JAVA_OFFSET_SECONDS) {
                // Python allows offsets up to 23:59; java.time stops at 18:00, so keep the same instant in UTC.
                return local.minusSeconds(offsetSeconds).atOffset(ZoneOffset.UTC);
            }
            return local.atOffset(ZoneOffset.ofTotalSeconds(offsetSeconds));
        }

        private static LocalDate parseDate(String text) {
            if (text.length() < 10) {
                throw fail(text, "input is too short");
            }
            Cursor cursor = new Cursor(text, 0);
            int year = cursor.digits4();
            cursor.expect('-');
            int month = cursor.digits2("month");
            cursor.expect('-');
            int day = cursor.digits2("day");
            checkYear(year);
            try {
                return LocalDate.of(year, month, day);
            } catch (DateTimeException ex) {
                throw fail(text, ex.getMessage());
            }
        }

        private static void checkYear(int year) {
            if (year < 1 || year > 9999) {
                throw new DateTimeException("year " + year + " is out of range");
            }
        }

        private static DateTimeParseException fail(String text, String reason) {
            return new DateTimeParseException("Input should be a valid datetime, " + reason, text, 0);
        }

        /** Position-tracking reader over the input text. */
        private static final class Cursor {
            private final String text;

            private int pos;

            Cursor(String text, int pos) {
                this.text = text;
                this.pos = pos;
            }

            int peek() {
                return pos < text.length() ? text.charAt(pos) : -1;
            }

            void expect(char ch) {
                if (peek() != ch) {
                    throw fail(text, "invalid character, expected '" + ch + "'");
                }
                pos++;
            }

            int digit(String what) {
                int ch = peek();
                if (ch < '0' || ch > '9') {
                    throw fail(text, "invalid character in " + what);
                }
                pos++;
                return ch - '0';
            }

            int digits2(String what) {
                return digit(what) * 10 + digit(what);
            }

            int digits4() {
                return digits2("year") * 100 + digits2("year");
            }

            int fraction() {
                int micro = 0;
                int count = 0;
                while (peek() >= '0' && peek() <= '9') {
                    if (count < MAX_FRACTION_DIGITS) {
                        micro = micro * 10 + (peek() - '0');
                    }
                    count++;
                    pos++;
                }
                if (count == 0) {
                    throw fail(text, "second fraction missing");
                }
                for (int i = count; i < MAX_FRACTION_DIGITS; i++) {
                    micro *= 10;
                }
                return micro;
            }

            int offsetSeconds(boolean negative) {
                int hours = digits2("timezone hour");
                int minutes = 0;
                if (peek() == ':') {
                    pos++;
                    minutes = digits2("timezone minute");
                } else if (peek() >= '0' && peek() <= '9') {
                    minutes = digits2("timezone minute");
                }
                if (minutes > 59) {
                    throw fail(text, "timezone minute out of range");
                }
                int total = hours * 3600 + minutes * 60;
                if (total >= SECONDS_PER_DAY) {
                    throw fail(text, "timezone offset must be less than 24 hours");
                }
                return negative ? -total : total;
            }
        }
    }
}
