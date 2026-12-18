/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Port of agent_runtime/metrics.py (MetricsRegistry).
 *
 * <p>Per-endpoint request counts / latency window / ring buffer of recent errors (data source of
 * {@code /visualization/stats}). Zero dependencies, pure memory; one instance per application (Python hangs it
 * on {@code app.asgi.state.metrics}, not on module state, so two-instance test harnesses stay independent).
 * Latency percentiles are computed at read time (bounded window, 1024 samples); the error ring holds 200 entries,
 * newest first. Single-process view - every replica counts its own requests.
 *
 * <p>Thread-safe (Python runs on one event loop; Spring MVC serves requests on many threads, so every method
 * synchronizes on the registry).
 *
 * @since 2026-12-18
 */
public class MetricsRegistry {
    private final double startedAt;

    private final int latencyWindow;

    private final int errorCapacity;

    private final Clock clock;

    private final Map<String, EndpointStats> endpoints = new TreeMap<>();

    private final Deque<Map<String, Object>> recentErrors = new ArrayDeque<>();

    /**
     * Registry with the default window (1024) and error capacity (200) on the system UTC clock.
     */
    public MetricsRegistry() {
        this(Metrics.LATENCY_WINDOW, Metrics.ERROR_CAPACITY, Clock.systemUTC());
    }

    /**
     * Registry with explicit sizes.
     *
     * @param latencyWindow latency samples kept per endpoint (percentile window)
     * @param errorCapacity capacity of the recent-errors ring
     * @param clock clock for {@code started_at}, uptime and error timestamps
     */
    public MetricsRegistry(int latencyWindow, int errorCapacity, Clock clock) {
        this.clock = clock;
        this.startedAt = epochSeconds();
        this.latencyWindow = latencyWindow;
        this.errorCapacity = errorCapacity;
    }

    /**
     * Start time (Python attribute {@code started_at}).
     *
     * @return epoch seconds (float)
     */
    public double startedAt() {
        return startedAt;
    }

    // -------------------------------------------------------------- write

    /**
     * Records one request.
     *
     * @param endpoint endpoint (message type)
     * @param ok whether the request succeeded
     * @param errorCode error code, {@code null} for none ({@code UNKNOWN} is recorded for a failure without code)
     * @param durationMs duration in milliseconds
     * @param requestId request id, may be {@code null}
     * @param sessionId session id, may be {@code null}
     * @param detail error detail (truncated to 300 characters), may be {@code null}
     */
    public synchronized void observeRequest(String endpoint, boolean ok, String errorCode, double durationMs,
        String requestId, String sessionId, String detail) {
        EndpointStats stats = endpoints.computeIfAbsent(endpoint, k -> new EndpointStats(latencyWindow));
        stats.total += 1;
        if (ok) {
            stats.ok += 1;
        } else {
            stats.error += 1;
            String code = errorCode == null || errorCode.isEmpty() ? "UNKNOWN" : errorCode;
            stats.byErrorCode.merge(code, 1, Integer::sum);
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("ts", round(epochSeconds(), 3));
            record.put("endpoint", endpoint);
            record.put("error_code", code);
            record.put("request_id", requestId == null ? "" : requestId);
            record.put("session_id", sessionId == null ? "" : sessionId);
            record.put("duration_ms", round(durationMs, 1));
            record.put("detail", truncate(detail == null ? "" : detail, Metrics.DETAIL_MAX));
            if (errorCapacity > 0) {
                if (recentErrors.size() >= errorCapacity) {
                    recentErrors.pollFirst();
                }
                recentErrors.addLast(record);
            }
        }
        stats.addDuration(durationMs);
        stats.durationMsMax = Math.max(stats.durationMsMax, durationMs);
    }

    /**
     * Records one request without ids or detail.
     *
     * @param endpoint endpoint (message type)
     * @param ok whether the request succeeded
     * @param errorCode error code, {@code null} for none
     * @param durationMs duration in milliseconds
     */
    public void observeRequest(String endpoint, boolean ok, String errorCode, double durationMs) {
        observeRequest(endpoint, ok, errorCode, durationMs, null, null, "");
    }

    // -------------------------------------------------------------- read

    /**
     * Read-only snapshot (percentiles computed at read time; momentary inconsistency allowed).
     *
     * @return {@code started_at, uptime_sec, latency_window, requests{total,ok,error}, endpoints{...}}
     */
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> endpointsOut = new LinkedHashMap<>();
        long totalReq = 0;
        long totalOk = 0;
        long totalErr = 0;
        for (Map.Entry<String, EndpointStats> entry : endpoints.entrySet()) {
            EndpointStats stats = entry.getValue();
            List<Double> ordered = new ArrayList<>(stats.durations);
            Collections.sort(ordered);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("total", stats.total);
            item.put("ok", stats.ok);
            item.put("error", stats.error);
            item.put("by_error_code", new LinkedHashMap<>(stats.byErrorCode));
            item.put("p50_ms", round(Metrics.percentile(ordered, 0.50), 1));
            item.put("p95_ms", round(Metrics.percentile(ordered, 0.95), 1));
            item.put("max_ms", round(stats.durationMsMax, 1));
            endpointsOut.put(entry.getKey(), item);
            totalReq += stats.total;
            totalOk += stats.ok;
            totalErr += stats.error;
        }
        Map<String, Object> requests = new LinkedHashMap<>();
        requests.put("total", totalReq);
        requests.put("ok", totalOk);
        requests.put("error", totalErr);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("started_at", startedAt);
        out.put("uptime_sec", round(epochSeconds() - startedAt, 1));
        out.put("latency_window", latencyWindow);
        out.put("requests", requests);
        out.put("endpoints", endpointsOut);
        return out;
    }

    /**
     * Most recent 50 errors (newest first).
     *
     * @return error records
     */
    public List<Map<String, Object>> recentErrors() {
        return recentErrors(50);
    }

    /**
     * Most recent errors (newest first).
     *
     * @param limit maximum number of records; {@code <= 0} returns an empty list
     * @return error records (copies)
     */
    public synchronized List<Map<String, Object>> recentErrors(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (limit <= 0) {
            return out;
        }
        java.util.Iterator<Map<String, Object>> it = recentErrors.descendingIterator();
        while (it.hasNext() && out.size() < limit) {
            out.add(new LinkedHashMap<>(it.next()));
        }
        return out;
    }

    private double epochSeconds() {
        return clock.millis() / 1000.0;
    }

    /** Python {@code round(value, digits)} (exact binary value, half-even). */
    static double round(double value, int digits) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return value;
        }
        return new BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).doubleValue();
    }

    private static String truncate(String text, int maxCodePoints) {
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints));
    }
}
