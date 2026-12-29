/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.runtime.service.Envelope;
import com.openjiuwen.runtime.service.Metadata;
import com.openjiuwen.runtime.service.ResponseEnvelope;

/**
 * Port of agent_runtime/metrics.py (module-level constants and functions).
 *
 * <p>In-process request metrics plus the request summary log middleware (data source of
 * {@code /visualization/stats}). The middleware wraps the dispatch of the envelope endpoints (outermost): every
 * request of the external endpoints writes exactly one INFO summary line (touch/cleanup included). Handlers have
 * already turned exceptions into error envelopes, so the middleware reads {@code response.ok/error_code}, i.e.
 * the result the client finally sees; its own exception branch is only a defence (an exception thrown before
 * the envelope was built).
 *
 * @since 2026-12-18
 */
public final class Metrics {
    /** Latest latency samples kept per endpoint (percentile window). */
    public static final int LATENCY_WINDOW = 1024;

    /** Capacity of the recent_errors ring. */
    public static final int ERROR_CAPACITY = 200;

    /** Truncation length of the error detail. */
    public static final int DETAIL_MAX = 300;

    /**
     * Slow-request triage threshold: the hot path is millisecond-level; a cold deploy (ready_timeout magnitude)
     * legitimately exceeds it - the line is only a "worth a look" triage entry, the exact semantics are the
     * duration_ms of the summary line.
     */
    public static final double SLOW_REQUEST_MS = 2000.0;

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime.metrics");

    private Metrics() {
    }

    /**
     * Percentile of a sorted list (0 for an empty list; no linear interpolation - operators only need the
     * magnitude).
     *
     * @param sortedValues ascending values
     * @param ratio ratio in [0, 1]
     * @return the percentile
     */
    static double percentile(List<Double> sortedValues, double ratio) {
        if (sortedValues.isEmpty()) {
            return 0.0;
        }
        int idx = Math.min((int) (sortedValues.size() * ratio), sortedValues.size() - 1);
        return sortedValues.get(idx);
    }

    /**
     * Router middleware factory: request context injection + one INFO summary line + metrics recording.
     *
     * @param registry metrics registry of the application
     * @return the middleware
     */
    public static Middleware requestMetricsMiddleware(MetricsRegistry registry) {
        return requestMetricsMiddleware(registry, System::nanoTime);
    }

    /**
     * {@link #requestMetricsMiddleware(MetricsRegistry)} on an explicit monotonic clock (Python
     * {@code time.monotonic}, replaced by a fake clock in tests).
     *
     * @param registry metrics registry of the application
     * @param monotonicNanos monotonic clock in nanoseconds
     * @return the middleware
     */
    public static Middleware requestMetricsMiddleware(MetricsRegistry registry, LongSupplier monotonicNanos) {
        return (instanceId, env, next) -> {
            Metadata metadata = env.metadata();
            String requestId = metadata == null ? "" : orEmpty(metadata.requestId());
            String sessionId = metadata == null ? "" : orEmpty(metadata.sessionId());
            String userId = metadata == null ? "" : orEmpty(metadata.userId());
            String endpoint = env.type() == null ? "?" : env.type();
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("request_id", requestId);
            fields.put("session_id", sessionId);
            fields.put("user_id", userId);
            fields.put("endpoint", env.type() == null ? "" : env.type());
            fields.put("instance_id", instanceId == null ? "" : instanceId);
            Logsetup.Token token = Logsetup.setRequestLogContext(fields);
            long t0 = monotonicNanos.getAsLong();
            boolean ok = true;
            String errorCode = null;
            String detail = "";
            try {
                ResponseEnvelope response = next.get();
                if (response != null) {
                    ok = response.ok();
                    errorCode = response.errorCode();
                    if (!ok) {
                        detail = orEmpty(response.errorMessage());
                    }
                }
                return response;
            } catch (RuntimeException | Error exc) {
                // Defence: the extreme path where something throws before the envelope is built (Python
                // `except Exception`); recorded as INTERNAL and re-raised unchanged.
                ok = false;
                errorCode = "INTERNAL";
                detail = exc.getClass().getSimpleName() + ": " + orEmpty(exc.getMessage());
                throw exc;
            } finally {
                double durationMs = (monotonicNanos.getAsLong() - t0) / 1_000_000.0;
                LOG.info("request: endpoint={} outcome={} error_code={} duration_ms={}",
                    endpoint, ok ? "ok" : "error", errorCode == null || errorCode.isEmpty() ? "-" : errorCode,
                    String.format(Locale.ROOT, "%.1f", durationMs));
                if (durationMs > SLOW_REQUEST_MS) {
                    // Slow-request triage line (the context tail is still bound, request_id/session_id correlate)
                    LOG.warn("request slow: endpoint={} outcome={} duration_ms={} threshold_ms={}",
                        endpoint, ok ? "ok" : "error", String.format(Locale.ROOT, "%.1f", durationMs),
                        String.format(Locale.ROOT, "%.0f", SLOW_REQUEST_MS));
                }
                registry.observeRequest(endpoint, ok, errorCode, durationMs, requestId, sessionId, detail);
                // Must run after the summary line
                Logsetup.resetRequestLogContext(token);
            }
        };
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * Router middleware (Python {@code middleware(ctx, env, nxt)}): wraps the dispatch of one envelope request.
     *
     * @since 2026-12-18
     */
    @FunctionalInterface
    public interface Middleware {
        /**
         * Runs the middleware around the next step of the chain.
         *
         * @param instanceId instance id of the serving process ({@code ctx.sysctx.instance_id}), may be
         *     {@code null}
         * @param env request envelope
         * @param next the rest of the chain; returns the response envelope ({@code null} for a streaming result)
         * @return the response envelope returned by {@code next}
         */
        ResponseEnvelope apply(String instanceId, Envelope<?> env, Supplier<ResponseEnvelope> next);
    }
}
