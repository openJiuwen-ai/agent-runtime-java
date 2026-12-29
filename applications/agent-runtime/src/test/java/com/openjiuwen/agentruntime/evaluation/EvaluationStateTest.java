/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of tests/evaluation/test_eval_state.py: samples / counters / reports + cluster key shape.
 *
 * @since 2026-12-18
 */
class EvaluationStateTest {
    private RedisFixture fixture;
    private EvaluationState state;

    @BeforeEach
    void setUp() {
        fixture = RedisFixture.start();
        state = new EvaluationState(fixture.redis(), RedisFixture.CONFIG);
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    @Test
    void keyPrefix_noUserPrefix_isHashTag() {
        // Given no user key prefix / When / Then: cluster compatible, the eval key space is one slot
        assertThat(State.keyPrefix(RedisFixture.CONFIG)).isEqualTo("{agent_runtime:eval}");
    }

    @Test
    void keys_shape_matchesPythonKeyNames() {
        // Given
        String prefix = State.keyPrefix(RedisFixture.CONFIG);
        EvalKeys k = state.keys();
        // When / Then
        assertThat(k.scopeSamples("s1")).isEqualTo(prefix + ":sample:scope:s1");
        assertThat(k.scopeCounters("s1")).isEqualTo(prefix + ":ct:scope:s1");
        assertThat(k.reportLatest()).isEqualTo(prefix + ":report:latest");
        assertThat(k.reportHistory()).isEqualTo(prefix + ":report:history");
    }

    @Test
    void keyPrefix_withUserPrefix_prependsIt() {
        // Given / When / Then
        assertThat(State.keyPrefix("u1:")).isEqualTo("u1:{agent_runtime:eval}");
    }

    @Test
    void bumpCounters_twice_accumulatesWithBoundedTtl() {
        // Given / When
        state.bumpCounters("s1", Map.of("route_total", 2, "route_ok", 1));
        state.bumpCounters("s1", Map.of("route_total", 3));
        // Then
        Map<String, Long> counters = state.readCounters("s1");
        assertThat(counters.get("route_total")).isEqualTo(5L);
        assertThat(counters.get("route_ok")).isEqualTo(1L);
        // Bounded TTL (25h; no leftovers after the scope disappears)
        Long ttl = fixture.redis().getExpire(state.keys().scopeCounters("s1"));
        assertThat(ttl).isGreaterThan(0L).isLessThanOrEqualTo(25L * 3600);
    }

    @Test
    void bumpCounters_zeroDelta_skipsField() {
        // Given / When
        Map<String, Integer> deltas = new LinkedHashMap<>();
        deltas.put("route_total", 0);
        deltas.put("route_ok", 1);
        state.bumpCounters("s1", deltas);
        // Then
        assertThat(state.readCounters("s1")).containsOnlyKeys("route_ok");
    }

    @Test
    void bumpEvent_emptyScope_isSilentNoop() {
        // Given / When
        state.bumpEvent("", "ev_reclaimed");
        // Then
        assertThat(state.readCounters("noscope")).isEmpty();
        assertThat(fixture.redis().keys("*")).isEmpty();
    }

    @Test
    void bumpEvent_scope_incrementsByOne() {
        // Given / When
        state.bumpEvent("s1", "ev_reclaimed");
        state.bumpEvent("s1", "ev_reclaimed");
        // Then
        assertThat(state.readCounters("s1")).containsEntry("ev_reclaimed", 2L);
    }

    @Test
    void samples_windowAndCorruptMember_filtersAscendingAndSkipsCorrupt() {
        // Given
        for (int i = 0; i < 5; i++) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("t", 1_000_000 + i * 30);
            rec.put("s", i);
            state.addSample("s1", 1_000_000 + i * 30, rec);
        }
        // When
        List<Map<String, Object>> points = state.samples("s1", 1_000_060);
        // Then ascending, window filtered
        assertThat(points).extracting(p -> p.get("s")).containsExactly(2, 3, 4);
        // A corrupt member (non-JSON stuffed by hand) is skipped without blowing up
        fixture.redis().opsForZSet().add(state.keys().scopeSamples("s1"), "not-json", 1.0);
        List<Map<String, Object>> all = state.samples("s1", 0);
        assertThat(all).hasSize(5);
    }

    @Test
    void samples_overLimit_keepsNewest() {
        // Given
        for (int i = 0; i < 5; i++) {
            state.addSample("s1", 100 + i, Map.of("t", 100 + i));
        }
        // When
        List<Map<String, Object>> points = state.samples("s1", 0, 2);
        // Then the newest two in ascending order
        assertThat(points).extracting(p -> p.get("t")).containsExactly(103, 104);
    }

    @Test
    void addSample_member_isCompactJson() {
        // Given
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("t", 5);
        rec.put("p", 1);
        // When
        state.addSample("s1", 5, rec);
        // Then: Python json.dumps(separators=(",", ":"))
        assertThat(fixture.redis().opsForZSet().range(state.keys().scopeSamples("s1"), 0, -1))
            .containsExactly("{\"t\":5,\"p\":1}");
    }

    @Test
    void writeReport_manyReports_roundTripsAndCapsHistory() {
        // Given / When
        for (int i = 0; i < State.REPORT_HISTORY_MAX + 5; i++) {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("generated_at", 1_000_000 + i);
            report.put("instance_id", "inst-" + i);
            report.put("llm", Map.of("status", "ok"));
            report.put("summary", Map.of("findings_total", i));
            report.put("findings", List.of(Map.of("id", "f" + i)));
            state.writeReport(report);
        }
        // Then
        Optional<Map<String, Object>> latest = state.latestReport();
        assertThat(latest).isPresent();
        assertThat(latest.get().get("instance_id")).isEqualTo("inst-" + (State.REPORT_HISTORY_MAX + 4));
        List<Map<String, Object>> history = state.listReports(500);
        assertThat(history).hasSize(State.REPORT_HISTORY_MAX);            // capacity trim
        assertThat(history.get(0).get("instance_id")).isEqualTo("inst-" + (State.REPORT_HISTORY_MAX + 4));
        assertThat(history.get(0)).doesNotContainKey("findings");          // slim entry
        assertThat(history.get(0)).containsOnlyKeys("generated_at", "instance_id", "llm", "summary");
        Long ttl = fixture.redis().getExpire(state.keys().reportHistory());
        assertThat(ttl).isGreaterThan(0L).isLessThanOrEqualTo((long) State.REPORT_TTL_SEC);
    }

    @Test
    void writeReport_floatGeneratedAt_historyScoreIsZero() {
        // Given: the evaluator writes generated_at as a float (round(time.time(), 3))
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generated_at", 1_797_588_000.123);
        report.put("instance_id", "inst");
        // When
        state.writeReport(report);
        // Then: Python to_int(float) parses str(float) and falls back to 0, so the history score is 0
        assertThat(fixture.redis().opsForZSet().rangeWithScores(state.keys().reportHistory(), 0, -1))
            .singleElement().satisfies(entry -> assertThat(entry.getScore()).isEqualTo(0.0));
        assertThat(state.listReports()).singleElement()
            .satisfies(entry -> assertThat(entry.get("generated_at")).isEqualTo(1_797_588_000.123));
    }

    @Test
    void listReports_default_returnsTen() {
        // Given
        for (int i = 0; i < 12; i++) {
            state.writeReport(Map.of("generated_at", i, "instance_id", "i" + i));
        }
        // When / Then
        assertThat(state.listReports()).hasSize(10);
    }

    @Test
    void latestReport_corrupt_returnsEmpty() {
        // Given
        fixture.redis().opsForValue().set(state.keys().reportLatest(), "not-json");
        // When / Then
        assertThat(state.latestReport()).isEmpty();
    }

    @Test
    void latestReport_absentOrNonObject_returnsEmpty() {
        // Given / When / Then
        assertThat(state.latestReport()).isEmpty();
        fixture.redis().opsForValue().set(state.keys().reportLatest(), "[1,2]");
        assertThat(state.latestReport()).isEmpty();
    }
}
