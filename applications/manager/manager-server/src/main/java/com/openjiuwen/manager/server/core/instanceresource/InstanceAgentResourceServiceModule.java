/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import com.openjiuwen.manager.server.infrastructure.Utils;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/instance_resource/instance_agent_resource_service.py (module-level functions).
 *
 * <p>Holds the pure helpers {@code grant_out} and {@code grant_expired}. The Python module also defines the class
 * {@code InstanceAgentResourceService}, hence the {@code Module} suffix of this class.
 *
 * @since 2026-12-18
 */
public final class InstanceAgentResourceServiceModule {
    private InstanceAgentResourceServiceModule() {
    }

    /**
     * Python {@code _g(row, key, default)}: {@code getattr(row, key, default)} on a record map. The default applies
     * only when the column is absent; a present {@code null} value is returned as {@code null}.
     *
     * @param row record
     * @param key column name
     * @param defaultValue value when the column is absent
     * @return the column value
     */
    static Object g(Map<String, ?> row, String key, Object defaultValue) {
        if (row == null || !row.containsKey(key)) {
            return defaultValue;
        }
        return row.get(key);
    }

    /**
     * Python {@code _g(row, key)} with a {@code None} default.
     *
     * @param row record
     * @param key column name
     * @return the column value or null
     */
    static Object g(Map<String, ?> row, String key) {
        return g(row, key, null);
    }

    /**
     * Python truthiness of a column value ({@code bool(value)}).
     *
     * @param value value
     * @return whether the value is truthy
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code str(value or "")}: falsy values become the empty string.
     *
     * @param value value
     * @return text form
     */
    static String text(Object value) {
        return truthy(value) ? String.valueOf(value) : "";
    }

    /**
     * Converts an {@code instance_agent_resource} row to the API shape (Python {@code grant_out}).
     *
     * @param row database record
     * @return response map in the Python key order
     */
    public static Map<String, Object> grantOut(Map<String, ?> row) {
        Object expr = g(row, "match_expr");
        if (expr == null) {
            expr = List.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", g(row, "id"));
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("resource_id", g(row, "resource_id"));
        out.put("resource_name", g(row, "resource_name"));
        out.put("resource_desc", g(row, "resource_desc"));
        out.put("ref_template_id", g(row, "ref_template_id"));
        out.put("match_expr", expr);
        out.put("granted_by", g(row, "granted_by"));
        out.put("expires_at", Utils.isoDatetime(g(row, "expires_at")));
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        out.put("data", g(row, "data"));
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }

    /**
     * Whether a grant has expired (Python {@code grant_expired}), using the system UTC clock.
     *
     * @param expiresAt expiry value: null, an ISO-8601 string or a datetime-like object
     * @return true when the expiry is at or before now; false for null or unparseable values
     */
    public static boolean grantExpired(Object expiresAt) {
        return grantExpired(expiresAt, Clock.systemUTC());
    }

    /**
     * Whether a grant has expired (Python {@code grant_expired}). Naive datetimes are treated as UTC; strings are
     * parsed as ISO-8601 (a trailing {@code Z} is accepted); unparseable strings and unknown types are not expired.
     *
     * @param expiresAt expiry value
     * @param clock clock giving "now"
     * @return true when the expiry is at or before now
     */
    public static boolean grantExpired(Object expiresAt, Clock clock) {
        if (expiresAt == null) {
            return false;
        }
        Optional<Instant> expiry = toInstant(expiresAt);
        return expiry.isPresent() && !expiry.get().isAfter(Instant.now(clock));
    }

    private static Optional<Instant> toInstant(Object value) {
        Instant result;
        if (value instanceof String) {
            return parseIso(((String) value).replace("Z", "+00:00"));
        } else if (value instanceof OffsetDateTime) {
            result = ((OffsetDateTime) value).toInstant();
        } else if (value instanceof ZonedDateTime) {
            result = ((ZonedDateTime) value).toInstant();
        } else if (value instanceof Instant) {
            result = (Instant) value;
        } else if (value instanceof LocalDateTime) {
            result = ((LocalDateTime) value).toInstant(ZoneOffset.UTC);
        } else if (value instanceof Timestamp) {
            // JDBC timestamps of naive DATETIME columns carry the stored wall time; Python treats it as UTC.
            result = ((Timestamp) value).toLocalDateTime().toInstant(ZoneOffset.UTC);
        } else if (value instanceof Date) {
            result = ((Date) value).toInstant();
        } else {
            // Python: any other type is "not a datetime" and therefore not expired.
            return Optional.empty();
        }
        return Optional.of(result);
    }

    /**
     * Mirrors {@code datetime.fromisoformat}: date-time with or without offset, space or {@code T} separator, or a
     * bare date (midnight). Empty where Python raises {@code ValueError}.
     */
    private static Optional<Instant> parseIso(String text) {
        String s = text;
        if (s.length() > 10 && s.charAt(10) == ' ') {
            s = s.substring(0, 10) + 'T' + s.substring(11);
        }
        try {
            if (s.length() <= 10) {
                return Optional.of(LocalDate.parse(s).atStartOfDay().toInstant(ZoneOffset.UTC));
            }
            TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(s, OffsetDateTime::from,
                    LocalDateTime::from);
            if (parsed instanceof OffsetDateTime) {
                return Optional.of(((OffsetDateTime) parsed).toInstant());
            }
            return Optional.of(((LocalDateTime) parsed).toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException exc) {
            // Python returns False when fromisoformat raises ValueError.
            return Optional.empty();
        }
    }
}
