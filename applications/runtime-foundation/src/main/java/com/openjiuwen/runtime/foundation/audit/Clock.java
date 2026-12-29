/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Port of the module-level functions of foundation/audit/clock.py (timestamp formatting).
 *
 * @since 2026-12-18
 */
public final class Clock {
    private static final DateTimeFormatter BASE_FORMAT =
        DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss", Locale.ROOT);

    private static final long MICROS_PER_SECOND = 1_000_000L;

    private Clock() {
    }

    /**
     * Formats a Unix timestamp with {@code format.timestamp_format} (millisecond precision by
     * default) in the local time zone, like Python {@code datetime.fromtimestamp}.
     *
     * @param ts Unix timestamp in seconds
     * @param pattern timestamp format; only {@link Constants#TIMESTAMP_FORMAT_DEFAULT} is supported
     * @return the formatted timestamp, for example {@code 20240420-18:50:00.123}
     * @throws FormatError for an unsupported pattern
     */
    public static String formatTimestamp(double ts, String pattern) {
        return formatTimestamp(ts, pattern, ZoneId.systemDefault());
    }

    /**
     * Formats a Unix timestamp with the default pattern.
     *
     * @param ts Unix timestamp in seconds
     * @return the formatted timestamp
     */
    public static String formatTimestamp(double ts) {
        return formatTimestamp(ts, Constants.TIMESTAMP_FORMAT_DEFAULT);
    }

    /**
     * Formats a Unix timestamp in the given zone.
     *
     * @param ts Unix timestamp in seconds
     * @param pattern timestamp format; only the default is supported
     * @param zone time zone
     * @return the formatted timestamp
     * @throws FormatError for an unsupported pattern
     */
    public static String formatTimestamp(double ts, String pattern, ZoneId zone) {
        if (!Constants.TIMESTAMP_FORMAT_DEFAULT.equals(pattern)) {
            throw new FormatError("unsupported timestamp format: " + Validator.pyRepr(pattern));
        }
        // Same rounding as CPython datetime.fromtimestamp: split with modf, round the fraction to
        // microseconds (half-even) and carry.
        long seconds = (long) ts;
        double frac = ts - seconds;
        long rawMicros = (long) Math.rint(frac * MICROS_PER_SECOND);
        seconds += Math.floorDiv(rawMicros, MICROS_PER_SECOND);
        long micros = Math.floorMod(rawMicros, MICROS_PER_SECOND);
        LocalDateTime dt = LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds, micros * 1000L), zone);
        return BASE_FORMAT.format(dt) + String.format(Locale.ROOT, ".%03d", micros / 1000L);
    }
}
