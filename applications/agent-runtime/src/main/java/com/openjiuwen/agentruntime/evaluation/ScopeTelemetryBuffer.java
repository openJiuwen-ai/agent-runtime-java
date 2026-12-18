/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/evaluation/collector.py (class ScopeTelemetryBuffer).
 *
 * <p>Hot-path counter buffer for route/acquire (pure memory, never throws; drain takes everything and resets).
 * Counts only touch process memory, zero Redis round trips; each replica runs one flusher that every 5s
 * batch-HINCRBYs into {@code {agent_runtime:eval}:ct:scope:{sid}}. The evaluation job runs on one elected
 * replica and cannot read the memory buckets of the others, so the <b>evaluation data source must be the Redis
 * aggregate</b>; memory is only a buffer.
 *
 * <p>Python relies on the single event loop for exclusion; the Java methods are {@code synchronized} because
 * request threads call them concurrently.
 *
 * @since 2026-12-18
 */
@Component
public class ScopeTelemetryBuffer {
    private static final Logger LOG = LoggerFactory.getLogger(ScopeTelemetryBuffer.class);

    /** Python {@code str.split()} with no argument: any Unicode whitespace run. */
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final int maxScopes;

    /** Access-ordered map used as LRU: an accessed bucket moves to the tail, the head is evicted on overflow. */
    private final LinkedHashMap<String, Map<String, Long>> data = new LinkedHashMap<>(16, 0.75f, true);

    private boolean evictedWarned;

    /**
     * Creates the buffer with the default scope cap (1024).
     */
    @Autowired
    public ScopeTelemetryBuffer() {
        this(Collector.BUFFER_MAX_SCOPES);
    }

    /**
     * Creates the buffer with an explicit scope cap.
     *
     * @param maxScopes maximum number of distinct scopes kept in memory
     */
    public ScopeTelemetryBuffer(int maxScopes) {
        this.maxScopes = maxScopes;
    }

    // -------------------------------------------------------------- writes (hot path)

    /**
     * Counts a route result (called after resolve, once scope_id is known).
     *
     * @param scopeId scope id (null tolerated)
     * @param ok whether the route succeeded
     * @param code error code of a failed route, may be null
     */
    public synchronized void observeRoute(String scopeId, boolean ok, String code) {
        try {
            Map<String, Long> bucket = bucket(scopeId);
            bucket.merge("route_total", 1L, Long::sum);
            if (ok) {
                bucket.merge("route_ok", 1L, Long::sum);
            } else {
                String field = Collector.ERROR_FIELDS.getOrDefault(code == null ? "" : code, "route_err_other");
                bucket.merge(field, 1L, Long::sum);
            }
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception: pass": hot-path instrumentation must never hurt the business path.
            LOG.debug("telemetry observe_route ignored", exc);
        }
    }

    /**
     * Counts an acquire result (outcome normalised to its first word; the error path passes "error").
     *
     * @param scopeId scope id (null tolerated)
     * @param outcome acquire outcome text, may be null or empty (counted as error)
     */
    public synchronized void observeAcquire(String scopeId, String outcome) {
        try {
            String key;
            if (outcome == null || outcome.isEmpty()) {
                key = "error";
            } else {
                String stripped = outcome.strip();
                if (stripped.isEmpty()) {
                    // Python: "".split()[0] raises IndexError, swallowed by the guard -> nothing is counted.
                    return;
                }
                key = WHITESPACE.split(stripped, 2)[0];
            }
            String field = Collector.ACQUIRE_FIELDS.getOrDefault(key, "acq_error");
            Map<String, Long> bucket = bucket(scopeId);
            bucket.merge(field, 1L, Long::sum);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception: pass": hot-path instrumentation must never hurt the business path.
            LOG.debug("telemetry observe_acquire ignored", exc);
        }
    }

    private Map<String, Long> bucket(String scopeId) {
        Map<String, Long> bucket = data.get(scopeId);
        if (bucket == null) {
            if (data.size() >= maxScopes) {
                if (!evictedWarned) {
                    LOG.warn("telemetry buffer scope cap hit ({}), evicting oldest", maxScopes);
                    evictedWarned = true;
                }
                // Python popitem(last=False); on an empty map (cap 0) it raises and the guard swallows it.
                Iterator<String> it = data.keySet().iterator();
                it.next();
                it.remove();
            }
            bucket = new LinkedHashMap<>();
            data.put(scopeId, bucket);
        }
        return bucket;
    }

    // -------------------------------------------------------------- reads (flusher)

    /**
     * Takes all accumulated counts and resets (flusher only; a failed flush is not replayed, the next round
     * carries on).
     *
     * @return scope id to field deltas, in LRU order (oldest first)
     */
    public synchronized Map<String, Map<String, Long>> drain() {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Long>> entry : data.entrySet()) {
            out.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        data.clear();
        return out;
    }
}
