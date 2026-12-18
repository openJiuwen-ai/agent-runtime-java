/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Clob;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Value conversions between Java values and JDBC column values, mirroring the SQLAlchemy type processors used by
 * the Python handler.
 *
 * <p>Datetime contract: every {@code datetime}/{@code datetime3} column value is returned as a UTC wall-clock
 * {@link LocalDateTime}. Aware inputs ({@link Instant}, {@link OffsetDateTime}, {@link ZonedDateTime},
 * {@link Date}) are converted to UTC before storage.
 *
 * @since 2026-12-18
 */
final class DbValues {
    /** SQLAlchemy SQLite DATETIME storage format: {@code %Y-%m-%d %H:%M:%S.%f}. */
    private static final DateTimeFormatter SQLITE_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.ROOT);
    private static final Pattern ISO_DATETIME = Pattern.compile(
            "^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[T ](\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(?:[.,](\\d+))?)?)?"
                    + "\\s*(Z|[+-]\\d{2}(?::?\\d{2})?)?\\s*$");
    private static final int NANO_DIGITS = 9;

    private DbValues() {
    }

    /**
     * Converts a datetime-like value to a UTC {@link LocalDateTime}.
     *
     * @param value LocalDateTime, Instant, OffsetDateTime, ZonedDateTime, Date, LocalDate, epoch millis or text
     * @return UTC wall-clock time
     * @throws IllegalArgumentException when the value cannot be interpreted as a datetime
     */
    static LocalDateTime toUtcLocalDateTime(Object value) {
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
        if (value instanceof Instant) {
            return LocalDateTime.ofInstant((Instant) value, ZoneOffset.UTC);
        }
        if (value instanceof Timestamp) {
            return LocalDateTime.ofInstant(((Timestamp) value).toInstant(), ZoneOffset.UTC);
        }
        if (value instanceof Date) {
            return LocalDateTime.ofInstant(((Date) value).toInstant(), ZoneOffset.UTC);
        }
        if (value instanceof LocalDate) {
            return ((LocalDate) value).atStartOfDay();
        }
        if (value instanceof Number) {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(((Number) value).longValue()), ZoneOffset.UTC);
        }
        if (value instanceof CharSequence) {
            return parseDateTime(value.toString());
        }
        throw new IllegalArgumentException("Unsupported datetime value type: " + value.getClass().getName());
    }

    /**
     * Parses an ISO-8601-like datetime string ({@code YYYY-MM-DD[( |T)HH:MM[:SS[.ffffff]]][Z|+hh:mm]}).
     *
     * @param text datetime text
     * @return UTC wall-clock time
     */
    static LocalDateTime parseDateTime(String text) {
        Matcher m = ISO_DATETIME.matcher(text.strip());
        if (!m.matches()) {
            throw new IllegalArgumentException("Couldn't parse datetime string: '" + text + "'");
        }
        int nanos = 0;
        if (m.group(7) != null) {
            String fraction = m.group(7);
            String padded = fraction.length() >= NANO_DIGITS ? fraction.substring(0, NANO_DIGITS)
                    : fraction + "0".repeat(NANO_DIGITS - fraction.length());
            nanos = Integer.parseInt(padded);
        }
        LocalDateTime local = LocalDateTime.of(
                Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                m.group(4) == null ? 0 : Integer.parseInt(m.group(4)),
                m.group(5) == null ? 0 : Integer.parseInt(m.group(5)),
                m.group(6) == null ? 0 : Integer.parseInt(m.group(6)),
                nanos);
        String zone = m.group(8);
        if (zone == null) {
            return local;
        }
        ZoneOffset offset = "Z".equals(zone) ? ZoneOffset.UTC : ZoneOffset.of(normalizeOffset(zone));
        return local.atOffset(offset).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static String normalizeOffset(String zone) {
        if (zone.length() == 3) {
            return zone + ":00";
        }
        if (zone.indexOf(':') < 0) {
            return zone.substring(0, 3) + ":" + zone.substring(3);
        }
        return zone;
    }

    /**
     * SQLAlchemy SQLite storage format of a datetime.
     *
     * @param value UTC wall-clock time
     * @return {@code YYYY-MM-DD HH:MM:SS.ffffff}
     */
    static String formatSqlite(LocalDateTime value) {
        return SQLITE_DATETIME.format(value);
    }

    /**
     * Python {@code datetime.isoformat(sep=sep)} of a naive datetime (fraction only when non-zero).
     *
     * @param value datetime
     * @param sep date/time separator
     * @return isoformat text
     */
    static String pyIsoformat(LocalDateTime value, char sep) {
        String base = String.format(Locale.ROOT, "%04d-%02d-%02d%c%02d:%02d:%02d", value.getYear(),
                value.getMonthValue(), value.getDayOfMonth(), sep, value.getHour(), value.getMinute(),
                value.getSecond());
        int micros = value.getNano() / 1000;
        if (micros == 0) {
            return base;
        }
        return base + String.format(Locale.ROOT, ".%06d", micros);
    }

    /**
     * Normalises a database boolean (Boolean, 0/1, "0"/"1"/"true"/"false").
     *
     * @param value raw value
     * @return Boolean or null
     */
    static Boolean toBoolean(Object value) {
        if (value == null || value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue() != 0;
        }
        String text = value.toString().strip().toLowerCase(Locale.ROOT);
        return "1".equals(text) || "true".equals(text) || "t".equals(text) || "y".equals(text)
                || "yes".equals(text);
    }

    /**
     * Integer column value: Integer when it fits, Long otherwise.
     *
     * @param value raw value
     * @return narrowed number or the raw value when not numeric
     */
    static Object toInteger(Object value) {
        if (value instanceof Integer || value == null) {
            return value;
        }
        if (value instanceof Short || value instanceof Byte) {
            return ((Number) value).intValue();
        }
        if (value instanceof Long || value instanceof BigInteger || value instanceof BigDecimal) {
            long l = ((Number) value).longValue();
            if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                return (int) l;
            }
            return l;
        }
        if (value instanceof Number) {
            return toInteger(BigDecimal.valueOf(((Number) value).doubleValue()));
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        return value;
    }

    /**
     * Big integer column value as Long.
     *
     * @param value raw value
     * @return Long or the raw value when not numeric
     */
    static Object toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return value;
    }

    /**
     * Float column value as Double.
     *
     * @param value raw value
     * @return Double or the raw value when not numeric
     */
    static Object toDouble(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        return value;
    }

    /**
     * Reads a CLOB fully, otherwise returns the value unchanged.
     *
     * @param value raw value
     * @return String for CLOBs, the value otherwise
     * @throws SQLException when the CLOB cannot be read
     */
    static Object unwrapClob(Object value) throws SQLException {
        if (!(value instanceof Clob)) {
            return value;
        }
        Clob clob = (Clob) value;
        StringBuilder out = new StringBuilder();
        char[] buffer = new char[4096];
        try (Reader reader = clob.getCharacterStream()) {
            int n = reader.read(buffer);
            while (n >= 0) {
                out.append(buffer, 0, n);
                n = reader.read(buffer);
            }
        } catch (IOException e) {
            throw new SQLException("Failed to read CLOB value", e);
        }
        return out.toString();
    }
}
