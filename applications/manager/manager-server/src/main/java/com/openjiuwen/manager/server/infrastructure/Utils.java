/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/**
 * Port of manager_server/infrastructure/utils.py.
 *
 * <p>General helpers of the infrastructure layer. Datetimes follow Python semantics: a naive value
 * ({@link LocalDateTime}, as returned by the database handler) is treated as UTC, and ISO strings use the
 * Python {@code datetime.isoformat()} layout (microseconds only when non-zero, {@code +HH:MM} offset).
 *
 * @since 2026-12-18
 */
public final class Utils {
    private Utils() {
    }

    /**
     * Current time as an aware UTC datetime (Python {@code datetime.now(timezone.utc)}).
     *
     * @return now in UTC
     */
    public static OffsetDateTime utcNow() {
        return utcNow(Clock.systemUTC());
    }

    /**
     * Current time of a clock as an aware UTC datetime (testable variant of {@link #utcNow()}).
     *
     * @param clock time source
     * @return now in UTC
     */
    public static OffsetDateTime utcNow(Clock clock) {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
    }

    /**
     * Formats a datetime as an ISO-8601 UTC string ending in {@code Z}; {@code null} gives {@code null}.
     *
     * <p>Accepts {@link OffsetDateTime}, {@link ZonedDateTime}, {@link LocalDateTime} (naive = UTC),
     * {@link Instant} and {@link Date}/{@link java.sql.Timestamp}. Other values (for example a datetime already
     * stored as text) are returned through {@link String#valueOf(Object)}.
     *
     * @param dt datetime or {@code null}
     * @return ISO string, {@code +00:00} replaced by {@code Z}; {@code null} for {@code null}
     */
    public static String isoDatetime(Object dt) {
        if (dt == null) {
            return null;
        }
        return toAware(dt)
            .map(aware -> pyIsoformat(aware).replace("+00:00", "Z"))
            .orElseGet(() -> String.valueOf(dt));
    }

    /**
     * Generates a UUID v4 string.
     *
     * @return random UUID text
     */
    public static String newUuid4() {
        return UUID.randomUUID().toString();
    }

    /**
     * Strips leading/trailing whitespace; {@code null} or a blank string gives {@code null}.
     *
     * @param value raw value
     * @return stripped value or {@code null}
     */
    public static String stripOptional(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * Python {@code format_ts}: {@code null} gives {@code ""}; a datetime gives its ISO string (naive = UTC,
     * offset kept as {@code +00:00}); anything else gives {@code str(val)}.
     *
     * @param val value
     * @return formatted text, never {@code null}
     */
    public static String formatTs(Object val) {
        if (val == null) {
            return "";
        }
        return toAware(val).map(Utils::pyIsoformat).orElseGet(() -> pyStr(val));
    }

    /**
     * Python {@code datetime.isoformat()} of an aware datetime:
     * {@code YYYY-MM-DDTHH:MM:SS[.ffffff]+HH:MM}.
     *
     * @param value aware datetime
     * @return ISO text in Python layout
     */
    public static String pyIsoformat(OffsetDateTime value) {
        StringBuilder sb = new StringBuilder(32);
        int year = value.getYear();
        sb.append(String.format("%04d-%02d-%02dT%02d:%02d:%02d", year, value.getMonthValue(),
            value.getDayOfMonth(), value.getHour(), value.getMinute(), value.getSecond()));
        int micros = value.getNano() / 1000;
        if (micros != 0) {
            sb.append(String.format(".%06d", micros));
        }
        int offsetSeconds = value.getOffset().getTotalSeconds();
        char sign = offsetSeconds < 0 ? '-' : '+';
        int abs = Math.abs(offsetSeconds);
        sb.append(sign).append(String.format("%02d:%02d", abs / 3600, (abs % 3600) / 60));
        if (abs % 60 != 0) {
            sb.append(String.format(":%02d", abs % 60));
        }
        return sb.toString();
    }

    private static Optional<OffsetDateTime> toAware(Object value) {
        if (value instanceof OffsetDateTime odt) {
            return Optional.of(odt);
        }
        if (value instanceof ZonedDateTime zdt) {
            return Optional.of(zdt.toOffsetDateTime());
        }
        if (value instanceof LocalDateTime ldt) {
            return Optional.of(ldt.atOffset(ZoneOffset.UTC));
        }
        if (value instanceof Instant instant) {
            return Optional.of(instant.atOffset(ZoneOffset.UTC));
        }
        if (value instanceof java.sql.Timestamp ts) {
            // JDBC timestamps of naive columns carry the UTC wall clock in local fields.
            return Optional.of(ts.toLocalDateTime().atOffset(ZoneOffset.UTC));
        }
        if (value instanceof Date date) {
            return Optional.of(date.toInstant().atOffset(ZoneOffset.UTC));
        }
        return Optional.empty();
    }

    private static String pyStr(Object value) {
        if (value instanceof Boolean b) {
            return b ? "True" : "False";
        }
        return String.valueOf(value);
    }
}
