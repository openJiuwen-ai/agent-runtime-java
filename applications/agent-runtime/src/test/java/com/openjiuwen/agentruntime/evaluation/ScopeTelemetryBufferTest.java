/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Port of the buffer part of tests/evaluation/test_collector.py.
 *
 * @since 2026-12-18
 */
class ScopeTelemetryBufferTest {
    @Test
    void observeAndDrain_mixedOutcomes_countsFieldsAndResets() {
        // Given
        ScopeTelemetryBuffer buf = new ScopeTelemetryBuffer();
        // When
        buf.observeRoute("s1", true, null);
        buf.observeRoute("s1", true, null);
        buf.observeRoute("s1", false, "SCOPE_FULL");
        buf.observeRoute("s1", false, "MYSTERY");       // unknown code -> other bucket
        buf.observeAcquire("s1", "reuse pod=x");        // normalised to the first word
        buf.observeAcquire("s1", "deployed pod=y");
        buf.observeAcquire("s1", "");                   // empty -> error
        Map<String, Map<String, Long>> drained = buf.drain();
        // Then
        assertThat(drained.get("s1")).isEqualTo(Map.of(
            "route_total", 4L, "route_ok", 2L,
            "route_err_scope_full", 1L, "route_err_other", 1L,
            "acq_reuse", 1L, "acq_deployed", 1L, "acq_error", 1L));
        assertThat(buf.drain()).isEmpty();              // reset after drain
    }

    @Test
    void observeRoute_overScopeCap_evictsOldest() {
        // Given
        ScopeTelemetryBuffer buf = new ScopeTelemetryBuffer(3);
        // When
        for (int i = 0; i < 5; i++) {
            buf.observeRoute("s" + i, true, null);
        }
        Map<String, Map<String, Long>> drained = buf.drain();
        // Then
        assertThat(drained).hasSize(3).doesNotContainKey("s0").containsKey("s4");
    }

    @Test
    void observeRoute_recentlyUsedScope_survivesEviction() {
        // Given: LRU, an accessed bucket moves to the tail
        ScopeTelemetryBuffer buf = new ScopeTelemetryBuffer(2);
        buf.observeRoute("a", true, null);
        buf.observeRoute("b", true, null);
        buf.observeRoute("a", true, null);
        // When
        buf.observeRoute("c", true, null);
        // Then
        assertThat(buf.drain()).containsOnlyKeys("a", "c");
    }

    @Test
    void observe_badInput_neverThrows() {
        // Given
        ScopeTelemetryBuffer buf = new ScopeTelemetryBuffer();
        // When
        buf.observeRoute(null, true, null);             // scope_id=None does not blow up
        buf.observeAcquire("s1", null);
        // Then
        Map<String, Map<String, Long>> drained = buf.drain();
        assertThat(drained.get("s1")).containsEntry("acq_error", 1L);
        assertThat(drained.get(null)).containsEntry("route_total", 1L);
    }

    @Test
    void observeAcquire_whitespaceOnly_countsNothing() {
        // Given: Python "  ".split()[0] raises IndexError, swallowed before the bucket is created
        ScopeTelemetryBuffer buf = new ScopeTelemetryBuffer();
        // When
        buf.observeAcquire("s1", "   ");
        // Then
        assertThat(buf.drain()).isEmpty();
    }

    @Test
    void observeAcquire_unknownOutcome_countsAsError() {
        // Given
        ScopeTelemetryBuffer buf = new ScopeTelemetryBuffer();
        // When
        buf.observeAcquire("s1", "weird thing");
        buf.observeAcquire("s1", "max_reached");
        // Then
        assertThat(buf.drain().get("s1")).isEqualTo(Map.of("acq_error", 1L, "acq_max_reached", 1L));
    }
}
