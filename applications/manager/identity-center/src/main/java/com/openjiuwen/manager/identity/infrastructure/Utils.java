/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Port of identity_center/infrastructure/utils.py.
 *
 * <p>Common helpers: UTC time, ids, string handling. Python {@code ValueError} is raised as
 * {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
public final class Utils {
    /** user_id / group_id: maximum length (matches the table definitions). */
    public static final int IDENTITY_ID_MAX_LENGTH = 64;

    /** user_id / group_id: only ASCII letters, digits, underscore and hyphen (pattern text). */
    public static final String IDENTITY_ID_PATTERN_STR = "^[A-Za-z0-9_-]+$";

    /** Compiled {@link #IDENTITY_ID_PATTERN_STR}. */
    public static final Pattern IDENTITY_ID_PATTERN = Pattern.compile(IDENTITY_ID_PATTERN_STR);

    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final int NANOS_PER_MICRO = 1000;
    private static final char FS = '\u001c';
    private static final char US = '\u001f';
    private static final char NEL = '\u0085';

    private Utils() {
    }

    /**
     * Current UTC time (aware, microsecond precision like Python {@code datetime}).
     *
     * @return now in UTC
     */
    public static OffsetDateTime utcNow() {
        return utcNow(Clock.systemUTC());
    }

    /**
     * Current UTC time from the given clock (aware, microsecond precision).
     *
     * @param clock clock
     * @return now in UTC
     */
    public static OffsetDateTime utcNow(Clock clock) {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * datetime to an ISO-8601 UTC string ending in {@code Z}; {@code null} returns {@code null} (Python None, used
     * directly as a JSON value). Naive values ({@link LocalDateTime}, as read from the database) are taken as UTC.
     * The fraction is printed only when the microseconds are non-zero, like Python {@code isoformat()}.
     *
     * @param dt LocalDateTime, OffsetDateTime, ZonedDateTime, Instant or java.util.Date; may be null
     * @return e.g. {@code 2026-12-18T10:20:30.123456Z}, or null
     * @throws IllegalArgumentException for other value types
     */
    public static String isoDatetime(Object dt) {
        if (dt == null) {
            return null;
        }
        LocalDateTime utc = toUtcLocal(dt);
        StringBuilder out = new StringBuilder(SECONDS.format(utc));
        int micros = utc.getNano() / NANOS_PER_MICRO;
        if (micros != 0) {
            out.append('.').append(String.format("%06d", micros));
        }
        return out.append('Z').toString();
    }

    private static LocalDateTime toUtcLocal(Object dt) {
        if (dt instanceof LocalDateTime) {
            return (LocalDateTime) dt;
        }
        if (dt instanceof OffsetDateTime) {
            return ((OffsetDateTime) dt).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
        if (dt instanceof ZonedDateTime) {
            return ((ZonedDateTime) dt).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
        if (dt instanceof Instant) {
            return LocalDateTime.ofInstant((Instant) dt, ZoneOffset.UTC);
        }
        if (dt instanceof Date) {
            return LocalDateTime.ofInstant(((Date) dt).toInstant(), ZoneOffset.UTC);
        }
        throw new IllegalArgumentException("not a datetime: " + dt.getClass().getName());
    }

    /**
     * New random id (UUID4 text).
     *
     * @return id
     */
    public static String newId() {
        return UUID.randomUUID().toString();
    }

    /**
     * New random UUID4 text.
     *
     * @return uuid
     */
    public static String newUuid4() {
        return UUID.randomUUID().toString();
    }

    /**
     * Strips a value; blank or null becomes {@code null} (Python None).
     *
     * @param value value, may be null
     * @return stripped value, or null when null or blank
     */
    public static String stripOptional(String value) {
        if (value == null) {
            return null;
        }
        String stripped = pyStrip(value);
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * Python {@code str.strip()}: removes leading and trailing characters for which {@code str.isspace()} is true,
     * which includes the no-break spaces (U+00A0, U+2007, U+202F), U+0085 and U+001C..U+001F that
     * {@link String#strip()} keeps.
     *
     * @param value value
     * @return stripped value
     */
    public static String pyStrip(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isPySpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || (c >= FS && c <= US) || c == NEL;
    }

    /**
     * Validates and returns the normalised user_id / group_id (field name {@code id}).
     *
     * @param value raw id
     * @return stripped id
     * @throws IllegalArgumentException when empty, too long or containing other characters
     */
    public static String validateIdentityId(String value) {
        return validateIdentityId(value, "id");
    }

    /**
     * Validates and returns the normalised user_id / group_id.
     *
     * @param value raw id
     * @param field field name used in the error message
     * @return stripped id
     * @throws IllegalArgumentException when empty, too long or containing other characters
     */
    public static String validateIdentityId(String value, String field) {
        String cleaned = pyStrip(value);
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        if (cleaned.codePointCount(0, cleaned.length()) > IDENTITY_ID_MAX_LENGTH) {
            throw new IllegalArgumentException(field + " must be at most " + IDENTITY_ID_MAX_LENGTH + " characters");
        }
        if (!IDENTITY_ID_PATTERN.matcher(cleaned).matches()) {
            throw new IllegalArgumentException(field + " may only contain letters, digits, underscore and hyphen");
        }
        return cleaned;
    }
}
