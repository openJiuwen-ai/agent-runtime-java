/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.openjiuwen.runtime.service.Envelope;
import com.openjiuwen.runtime.service.Metadata;
import com.openjiuwen.runtime.service.ResponseEnvelope;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Port of agent_runtime/tests/test_metrics.py: counter arithmetic, error buckets, latency window trimming, ring
 * capacity, and the middleware summary / slow-request lines.
 *
 * @since 2026-12-18
 */
class MetricsTest {
    private ListAppender<ILoggingEvent> appender;

    private Logger logger;

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger("agent_runtime.metrics");
        logger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
        logger.setLevel(null);
    }

    @Test
    void observeRequest_countersAndErrorBuckets_aggregated() {
        // Given
        MetricsRegistry reg = new MetricsRegistry();
        reg.observeRequest("route", true, null, 5);
        reg.observeRequest("route", true, null, 7);
        reg.observeRequest("route", false, "SCOPE_FULL", 5, "r1", "s1", "full");
        reg.observeRequest("touch", true, null, 1);
        // When
        Map<String, Object> snap = reg.snapshot();
        // Then
        assertThat(snap.get("requests")).isEqualTo(Map.of("total", 4L, "ok", 3L, "error", 1L));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> endpoints = (Map<String, Map<String, Object>>) snap.get("endpoints");
        Map<String, Object> route = endpoints.get("route");
        assertThat(route).containsEntry("total", 3).containsEntry("ok", 2).containsEntry("error", 1);
        assertThat(route.get("by_error_code")).isEqualTo(Map.of("SCOPE_FULL", 1));
        assertThat(route.get("max_ms")).isEqualTo(7.0);
        assertThat(endpoints).containsKey("touch");
        assertThat(snap.keySet()).containsExactly("started_at", "uptime_sec", "latency_window", "requests",
            "endpoints");

        List<Map<String, Object>> errors = reg.recentErrors();
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).containsEntry("error_code", "SCOPE_FULL").containsEntry("request_id", "r1")
            .containsEntry("session_id", "s1").containsEntry("detail", "full");
    }

    @Test
    void snapshot_latencyWindow_trimsOldSamples() {
        // Given a window of 4 and 10 samples
        MetricsRegistry reg = new MetricsRegistry(4, Metrics.ERROR_CAPACITY, Clock.systemUTC());
        for (int i = 0; i < 10; i++) {
            reg.observeRequest("route", true, null, i);
        }
        // When
        @SuppressWarnings("unchecked")
        Map<String, Object> snap = ((Map<String, Map<String, Object>>) reg.snapshot().get("endpoints")).get("route");
        // Then only the latest 4 samples (6,7,8,9) remain
        assertThat(snap.get("max_ms")).isEqualTo(9.0);
        // idx = int(4 * 0.5) = 2 -> [6,7,8,9][2]
        assertThat(snap.get("p50_ms")).isEqualTo(8.0);
        assertThat(snap.get("p95_ms")).isEqualTo(9.0);
    }

    @Test
    void recentErrors_capacityAndOrder_newestFirst() {
        // Given a ring of 3 and 5 errors
        MetricsRegistry reg = new MetricsRegistry(Metrics.LATENCY_WINDOW, 3, Clock.systemUTC());
        for (int i = 0; i < 5; i++) {
            reg.observeRequest("route", false, "E", 1.0, "r" + i, null, "");
        }
        // When
        List<Map<String, Object>> errors = reg.recentErrors();
        // Then
        assertThat(errors).extracting(e -> e.get("request_id")).containsExactly("r4", "r3", "r2");
        assertThat(reg.recentErrors(1).get(0)).containsEntry("request_id", "r4");
        assertThat(reg.recentErrors(0)).isEmpty();
    }

    @Test
    void observeRequest_errorRecord_pythonShape() {
        // Given a fixed clock and a long detail
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_123L), ZoneOffset.UTC);
        MetricsRegistry reg = new MetricsRegistry(Metrics.LATENCY_WINDOW, Metrics.ERROR_CAPACITY, clock);
        // When
        reg.observeRequest("route", false, null, 12.345, null, null, "x".repeat(400));
        // Then missing code -> UNKNOWN, durations rounded to 0.1, detail truncated to 300 chars
        Map<String, Object> record = reg.recentErrors().get(0);
        assertThat(record.keySet()).containsExactly("ts", "endpoint", "error_code", "request_id", "session_id",
            "duration_ms", "detail");
        assertThat(record).containsEntry("ts", 1_700_000_000.123).containsEntry("error_code", "UNKNOWN")
            .containsEntry("request_id", "").containsEntry("session_id", "").containsEntry("duration_ms", 12.3);
        assertThat((String) record.get("detail")).hasSize(300);
        assertThat(reg.snapshot()).containsEntry("started_at", 1_700_000_000.123).containsEntry("uptime_sec", 0.0);
    }

    // ---------------------------------------------------------------- middleware summary / slow request

    private static Envelope<Map<String, Object>> env(String userId) {
        Metadata metadata = new Metadata("r1", userId, null, "s1", null, null, null, null, null, null);
        return new Envelope<>("route", metadata, Map.of());
    }

    private static ResponseEnvelope okResponse() {
        return ResponseEnvelope.success("route", new Metadata("r1"), Map.of());
    }

    @Test
    void middleware_slowRequest_summaryAndWarning() {
        // Given a fake monotonic clock advanced inside the handler
        AtomicLong now = new AtomicLong();
        Metrics.Middleware middleware = Metrics.requestMetricsMiddleware(new MetricsRegistry(), now::get);
        long slowNanos = (long) ((Metrics.SLOW_REQUEST_MS / 1000 + 1) * 1_000_000_000L);
        // When
        ResponseEnvelope result = middleware.apply("i1", env(null), () -> {
            now.addAndGet(slowNanos);
            return okResponse();
        });
        // Then
        assertThat(result.ok()).isTrue();
        List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).anyMatch(m -> m.contains("request: endpoint=route outcome=ok"));
        assertThat(messages).anyMatch(m -> m.contains("request slow: endpoint=route outcome=ok"));

        // Given a fast request
        appender.list.clear();
        middleware.apply("i1", env(null), () -> {
            now.addAndGet(100_000_000L);
            return okResponse();
        });
        // Then only the summary line
        List<String> fast = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(fast).anyMatch(m -> m.contains("request: endpoint=route"));
        assertThat(fast).noneMatch(m -> m.contains("request slow"));
    }

    @Test
    void middleware_userId_boundToLogTail() {
        // Given
        Metrics.Middleware middleware = Metrics.requestMetricsMiddleware(new MetricsRegistry(), () -> 0L);
        AtomicReference<String> seen = new AtomicReference<>();
        // When a user id is present
        middleware.apply("i1", env("u-1"), () -> {
            seen.set(Logsetup.currentLogTail());
            return okResponse();
        });
        // Then
        assertThat(seen.get()).isEqualTo("request_id=r1 session_id=s1 user_id=u-1 endpoint=route instance_id=i1");
        // When it is absent the field does not appear
        middleware.apply("i1", env(null), () -> {
            seen.set(Logsetup.currentLogTail());
            return okResponse();
        });
        assertThat(seen.get()).isEqualTo("request_id=r1 session_id=s1 endpoint=route instance_id=i1");
        assertThat(Logsetup.currentLogTail()).isEmpty();
    }

    @Test
    void middleware_errorResponse_recordedWithDetail() {
        // Given
        MetricsRegistry reg = new MetricsRegistry();
        Metrics.Middleware middleware = Metrics.requestMetricsMiddleware(reg, () -> 0L);
        // When
        middleware.apply("i1", env(null), () -> ResponseEnvelope.error("route", new Metadata("r1"),
            "SCOPE_FULL", "scope full", 1));
        // Then
        assertThat(reg.recentErrors().get(0)).containsEntry("error_code", "SCOPE_FULL")
            .containsEntry("detail", "scope full").containsEntry("request_id", "r1");
        assertThat(appender.list).anyMatch(e -> e.getFormattedMessage()
            .equals("request: endpoint=route outcome=error error_code=SCOPE_FULL duration_ms=0.0"));
    }

    @Test
    void middleware_handlerThrows_recordedAsInternalAndRethrown() {
        // Given
        MetricsRegistry reg = new MetricsRegistry();
        Metrics.Middleware middleware = Metrics.requestMetricsMiddleware(reg, () -> 0L);
        // When / Then
        assertThatThrownBy(() -> middleware.apply("i1", env(null), () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(reg.recentErrors().get(0)).containsEntry("error_code", "INTERNAL")
            .containsEntry("detail", "IllegalStateException: boom");
        assertThat(Logsetup.currentLogTail()).isEmpty();
    }
}
