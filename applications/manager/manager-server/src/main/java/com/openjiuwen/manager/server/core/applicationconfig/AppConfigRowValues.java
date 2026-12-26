/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/application_config/logging_config.py.
 *
 * <p>Python value semantics shared by the ported modules {@code logging_config.py}, {@code memory_config.py},
 * {@code task_memory_config.py}, {@code user_preference_default.py}, {@code model_response_language_default.py}
 * and {@code log_masking_rule.py}: each of them repeats the same private helpers ({@code _format_ts},
 * {@code getattr(obj, name, default)}, {@code int(x or 0)}, {@code str(x or "")}, the "not synced" push result
 * and the {@code failed to sync to gateway: ...} error). They are kept here once.
 *
 * @since 2026-12-18
 */
final class AppConfigRowValues {
    private static final int SECONDS_PER_HOUR = 3600;
    private static final int SECONDS_PER_MINUTE = 60;
    private static final int NANOS_PER_MICRO = 1000;

    private AppConfigRowValues() {
    }

    /**
     * Python {@code getattr(obj, name, default)} over a DB row map.
     *
     * @param row DB row
     * @param name column name
     * @param defaultValue value used when the column is absent
     * @return the column value or the default
     */
    static Object attr(Map<String, Object> row, String name, Object defaultValue) {
        return row.containsKey(name) ? row.get(name) : defaultValue;
    }

    /**
     * Python module-level {@code _format_ts}: {@code datetime.isoformat()} with naive values treated as UTC and the
     * {@code +00:00} suffix replaced by {@code Z}.
     *
     * @param value datetime-like value or {@code null}
     * @return the formatted timestamp, empty for {@code null}
     */
    static Optional<String> formatTs(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        return Optional.of(isoformat(value).replace("+00:00", "Z"));
    }

    /**
     * Python {@code infrastructure.utils.format_ts(val) or None}: {@code datetime.isoformat()} (naive values treated
     * as UTC, the {@code +00:00} suffix kept), {@code str(val)} for other values, empty for {@code None}/empty.
     *
     * @param value datetime-like value or {@code null}
     * @return the formatted timestamp, empty when Python yields an empty string
     */
    static Optional<String> formatTsKeepOffset(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        String text = isoformat(value);
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    /**
     * Python {@code datetime.isoformat()} for an aware value (naive values get UTC).
     *
     * @param value datetime-like value; any other value is rendered with Python {@code str()}
     * @return the ISO-8601 text, e.g. {@code 2026-12-18T10:00:00.123456+00:00}
     */
    static String isoformat(Object value) {
        OffsetDateTime dt;
        if (value instanceof LocalDateTime) {
            dt = ((LocalDateTime) value).atOffset(ZoneOffset.UTC);
        } else if (value instanceof OffsetDateTime) {
            dt = (OffsetDateTime) value;
        } else if (value instanceof ZonedDateTime) {
            dt = ((ZonedDateTime) value).toOffsetDateTime();
        } else if (value instanceof Instant) {
            dt = ((Instant) value).atOffset(ZoneOffset.UTC);
        } else if (value instanceof Date) {
            dt = ((Date) value).toInstant().atOffset(ZoneOffset.UTC);
        } else {
            return PyCompat.str(value);
        }
        StringBuilder text = new StringBuilder(String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d",
                dt.getYear(), dt.getMonthValue(), dt.getDayOfMonth(), dt.getHour(), dt.getMinute(), dt.getSecond()));
        int micros = dt.getNano() / NANOS_PER_MICRO;
        if (micros != 0) {
            text.append(String.format(Locale.ROOT, ".%06d", micros));
        }
        int offset = dt.getOffset().getTotalSeconds();
        int abs = Math.abs(offset);
        text.append(offset < 0 ? '-' : '+')
                .append(String.format(Locale.ROOT, "%02d:%02d", abs / SECONDS_PER_HOUR,
                        (abs % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE));
        if (abs % SECONDS_PER_MINUTE != 0) {
            text.append(String.format(Locale.ROOT, ":%02d", abs % SECONDS_PER_MINUTE));
        }
        return text.toString();
    }

    /**
     * Python {@code infrastructure.utils.utc_now()}: aware UTC "now" with microsecond precision.
     *
     * @param clock clock to read
     * @return the current UTC time
     */
    static OffsetDateTime utcNow(Clock clock) {
        return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Python {@code int(value or 0)}.
     *
     * @param value raw value
     * @return the integer, 0 when the value is falsy
     * @throws IllegalArgumentException when Python {@code int()} would raise {@code ValueError}
     */
    static int intOrZero(Object value) {
        return pyInt(PyCompat.truthy(value) ? value : 0);
    }

    /**
     * Python {@code int(value)} for int, bool, float and str inputs.
     *
     * @param value raw value
     * @return the integer
     * @throws IllegalArgumentException when Python {@code int()} would raise {@code ValueError}
     */
    static int pyInt(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        return PyCompat.pyIntConvert(value)
                .orElseThrow(() -> new IllegalArgumentException(
                        "invalid literal for int() with base 10: " + PyCompat.repr(value)))
                .intValue();
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value raw value
     * @return the string, empty when the value is falsy
     */
    static String strOrEmpty(Object value) {
        return PyCompat.truthy(value) ? PyCompat.str(value) : "";
    }

    /**
     * Python {@code str(value or "").strip()} used for {@code cluster_id} normalisation.
     *
     * @param value raw value
     * @return the stripped string
     */
    static String stripOrEmpty(Object value) {
        return strOrEmpty(value).strip();
    }

    /**
     * Result returned by the push functions when there is no managed row (or nothing to push).
     *
     * @return {@code {"success_flag": true, "result": {"synced": false}, "transport": "http"}}
     */
    static Map<String, Object> notSynced() {
        return syncResult(false);
    }

    /**
     * Push result envelope {@code {"success_flag": true, "result": {"synced": <synced>}, "transport": "http"}}.
     *
     * @param synced value of {@code result.synced}
     * @return the envelope
     */
    static Map<String, Object> syncResult(Object synced) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("synced", synced);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success_flag", true);
        out.put("result", result);
        out.put("transport", "http");
        return out;
    }

    /**
     * Python {@code raise ValueError(f"failed to sync to gateway: {exc}") from exc}.
     *
     * @param cause the gateway failure
     * @return the exception to throw
     */
    static IllegalArgumentException gatewaySyncFailed(Exception cause) {
        String message = cause.getMessage() == null ? "" : cause.getMessage();
        return new IllegalArgumentException("failed to sync to gateway: " + message, cause);
    }
}
