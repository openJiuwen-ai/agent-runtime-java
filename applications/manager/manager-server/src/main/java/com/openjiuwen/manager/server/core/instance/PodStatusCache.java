/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Port of manager_server/core/instance/pod_status_cache.py.
 *
 * <p>Process-local in-memory cache of the AgentServer Pod status reported by each Gateway (Python keeps it in the
 * module-level {@code _CACHE} dict).
 *
 * @since 2026-12-18
 */
public final class PodStatusCache {
    /** Default staleness threshold of {@link #getPodStatusSnapshot(String)} in seconds. */
    public static final int DEFAULT_STALE_AFTER_SECONDS = 90;

    private static final Map<String, Map<String, Object>> CACHE = new ConcurrentHashMap<>();

    private static volatile Clock clock = Clock.systemUTC();

    private PodStatusCache() {
    }

    /**
     * Replaces the clock (tests only).
     *
     * @param newClock clock to use
     */
    static void setClock(Clock newClock) {
        clock = newClock;
    }

    /** Clears the cache (tests only). */
    static void clear() {
        CACHE.clear();
    }

    private static OffsetDateTime utcNow() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
    }

    /** Python {@code datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")}. */
    private static String isoNow() {
        OffsetDateTime now = utcNow();
        LocalDateTime local = now.toLocalDateTime();
        StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d",
                local.getYear(), local.getMonthValue(), local.getDayOfMonth(), local.getHour(), local.getMinute(),
                local.getSecond()));
        int micros = local.getNano() / 1000;
        if (micros != 0) {
            out.append(String.format(Locale.ROOT, ".%06d", micros));
        }
        return out.append('Z').toString();
    }

    /** Python {@code _parse_snapshot_time}: ISO text to an aware UTC datetime, empty when unparsable. */
    private static Optional<OffsetDateTime> parseSnapshotTime(Object value) {
        if (!(value instanceof String) || ((String) value).isBlank()) {
            return Optional.empty();
        }
        String text = ((String) value).strip();
        if (text.endsWith("Z")) {
            text = text.substring(0, text.length() - 1) + "+00:00";
        }
        if (text.length() > 10 && text.charAt(10) == ' ') {
            text = text.substring(0, 10) + 'T' + text.substring(11);
        }
        Optional<OffsetDateTime> parsed = tryParse(text, ParseKind.OFFSET);
        if (parsed.isEmpty()) {
            parsed = tryParse(text, ParseKind.LOCAL);
        }
        if (parsed.isEmpty()) {
            parsed = tryParse(text, ParseKind.DATE);
        }
        return parsed;
    }

    /** Accepted ISO forms of {@code datetime.fromisoformat}. */
    private enum ParseKind {
        OFFSET, LOCAL, DATE
    }

    private static Optional<OffsetDateTime> tryParse(String text, ParseKind kind) {
        try {
            switch (kind) {
                case OFFSET:
                    return Optional.of(OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC));
                case LOCAL:
                    // Naive timestamps are treated as UTC.
                    return Optional.of(LocalDateTime.parse(text).atOffset(ZoneOffset.UTC));
                default:
                    return Optional.of(LocalDate.parse(text).atStartOfDay().atOffset(ZoneOffset.UTC));
            }
        } catch (DateTimeParseException exc) {
            return Optional.empty();
        }
    }


    /**
     * Stores the latest Pod status reported by a Gateway.
     *
     * @param clusterId instance id
     * @param snapshotTime snapshot time reported by the Gateway, or null for now
     * @param data reported payload (merged on top of the cache metadata)
     * @return a deep copy of the stored snapshot
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public static Map<String, Object> updatePodStatusSnapshot(String clusterId, String snapshotTime,
            Map<String, ?> data) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("source", "gateway_report");
        stored.put("cluster_id", jid);
        stored.put("snapshot_time", snapshotTime == null || snapshotTime.isEmpty() ? isoNow() : snapshotTime);
        stored.put("received_at", isoNow());
        if (data != null) {
            for (Map.Entry<String, ?> entry : data.entrySet()) {
                stored.put(entry.getKey(), deepCopy(entry.getValue()));
            }
        }
        CACHE.put(jid, stored);
        return deepCopyMap(stored);
    }

    /**
     * Reads the latest snapshot with the default 90 s staleness threshold.
     *
     * @param clusterId instance id
     * @return the snapshot with {@code stale} / {@code snapshot_age_seconds}, or empty
     */
    public static Optional<Map<String, Object>> getPodStatusSnapshot(String clusterId) {
        return getPodStatusSnapshot(clusterId, DEFAULT_STALE_AFTER_SECONDS);
    }

    /**
     * Reads the latest Pod status snapshot of a Gateway and adds staleness information.
     *
     * @param clusterId instance id
     * @param staleAfterSeconds age above which the snapshot is stale
     * @return a deep copy of the snapshot with {@code stale} and {@code snapshot_age_seconds}, or empty
     */
    public static Optional<Map<String, Object>> getPodStatusSnapshot(String clusterId, int staleAfterSeconds) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> snapshot = CACHE.get(jid);
        if (snapshot == null) {
            return Optional.empty();
        }

        Map<String, Object> result = deepCopyMap(snapshot);
        Optional<OffsetDateTime> snapshotDt = parseSnapshotTime(result.get("snapshot_time"));
        if (snapshotDt.isEmpty()) {
            snapshotDt = parseSnapshotTime(result.get("received_at"));
        }
        if (snapshotDt.isEmpty()) {
            result.put("stale", Boolean.TRUE);
            result.put("snapshot_age_seconds", null);
            return Optional.of(result);
        }

        long age = Math.max(0L, Duration.between(snapshotDt.get(), utcNow()).getSeconds());
        result.put("snapshot_age_seconds", age);
        result.put("stale", age > staleAfterSeconds);
        return Optional.of(result);
    }

    private static Map<String, Object> deepCopyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), deepCopy(entry.getValue()));
        }
        return copy;
    }

    private static Object deepCopy(Object value) {
        if (value instanceof Map) {
            return deepCopyMap((Map<?, ?>) value);
        }
        if (value instanceof Collection) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (Collection<?>) value) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }
}
