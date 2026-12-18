/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.Routing;
import com.openjiuwen.agentruntime.sessionmanager.RoutingScopeDef;
import com.openjiuwen.agentruntime.sessionmanager.RoutingSnapshot;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.agentruntime.sessionmanager.Template;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of the collector part of tests/evaluation/test_collector.py.
 *
 * @since 2026-12-18
 */
class EvaluationCollectorTest {
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");

    private RedisFixture fixture;
    private SessionState sm;
    private ResourceState rm;
    private EvaluationState evalState;
    private EvaluationCollector collector;

    @BeforeEach
    void setUp() {
        fixture = RedisFixture.start();
        sm = new SessionState(fixture.redis(), RedisFixture.CONFIG);
        rm = new ResourceState(fixture.redis(), RedisFixture.CONFIG);
        evalState = new EvaluationState(fixture.redis(), RedisFixture.CONFIG);
        collector = new EvaluationCollector(evalState, sm, rm, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    /** Stores the snapshot JSON in Redis (production read path: routing_snapshot_raw). */
    private void seedSnapshot(Map<String, Template> templates, List<RoutingScopeDef> scopes) {
        sm.writeRoutingSnapshot(Routing.snapshotToJson(new RoutingSnapshot(1, templates, scopes)));
    }

    private static Template template(String id, Object... kv) {
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", id);
        for (int i = 0; i < kv.length; i += 2) {
            kwargs.put((String) kv[i], kv[i + 1]);
        }
        return Template.fromKwargs(kwargs);
    }

    @Test
    void scopeInventory_noSnapshot_returnsEmptyWithoutRebuild() {
        // Given no snapshot / When
        List<Map<String, Object>> rows = collector.scopeInventory();
        // Then: empty, and the snapshot key is never written back (read-only discipline, H0 contract)
        assertThat(rows).isEmpty();
        assertThat(sm.routingSnapshotRaw()).isEmpty();
    }

    @Test
    void scopeInventory_corruptSnapshot_returnsEmpty() {
        // Given
        sm.writeRoutingSnapshot("{not json");
        // When / Then
        assertThat(collector.scopeInventory()).isEmpty();
    }

    @Test
    void scopeInventory_unionOfRmAndSnapshot_classifiesPhases() {
        // Given
        Template tpl = template("t1");
        RoutingScopeDef active = new RoutingScopeDef("s-active", 0, "t1", "", null);
        // Expired -> disabled (enabled was removed, lifecycle = existence + expires_at)
        RoutingScopeDef disabled = new RoutingScopeDef("s-off", 1, "t1", "", null,
            LocalDateTime.now(ZoneOffset.UTC).minusHours(1), null);
        seedSnapshot(Map.of("t1", tpl), List.of(active, disabled));
        // Always through save_scope_config (the single RM write point, which also registers the scope index)
        rm.saveScopeConfig("s-active", Map.of("min_idle_pods", "1", "max_pods", "2"));
        rm.saveScopeConfig("s-off", Map.of("min_idle_pods", "0"));
        rm.saveScopeConfig("s-ghost", Map.of("min_idle_pods", "0"));
        // When
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> row : collector.scopeInventory()) {
            rows.put((String) row.get("scope_id"), row);
        }
        // Then
        assertThat(rows.keySet()).containsExactly("s-active", "s-ghost", "s-off");   // sorted
        assertThat(rows.get("s-active").get("phase")).isEqualTo(Collector.PHASE_ACTIVE);
        assertThat(rows.get("s-off").get("phase")).isEqualTo(Collector.PHASE_DISABLED);
        assertThat(rows.get("s-ghost").get("phase")).isEqualTo(Collector.PHASE_ORPHAN_RM);
        assertThat(((Template) rows.get("s-active").get("template")).templateId()).isEqualTo("t1");
        assertThat(rows.get("s-ghost").get("routing")).isNull();
        assertThat(rows.get("s-ghost").get("template")).isNull();
        assertThat(rows.get("s-ghost").get("rm_config")).isEqualTo(Map.of("min_idle_pods", "0"));
        assertThat(rows.get("s-active").keySet()).containsExactly(
            "scope_id", "phase", "routing", "template", "rm_config", "pods", "idle", "deploying", "session_count");
    }

    @Test
    void scopeInventory_snapshotOnlyScope_isMissingRmConfig() {
        // Given
        seedSnapshot(Map.of("t1", template("t1")), List.of(new RoutingScopeDef("s1", 0, "t1", "", null)));
        // When
        List<Map<String, Object>> rows = collector.scopeInventory();
        // Then
        assertThat(rows.get(0).get("phase")).isEqualTo(Collector.PHASE_MISSING_RM_CFG);
        assertThat(rows.get(0).get("rm_config")).isEqualTo(Map.of());
    }

    @Test
    void phase_classification_matchesPython() {
        // Given
        RoutingScopeDef live = new RoutingScopeDef("s", 0, "t", "", null);
        Template tpl = template("t");
        // When / Then
        assertThat(EvaluationCollector.phase("s", null, null, true)).isEqualTo(Collector.PHASE_ORPHAN_RM);
        assertThat(EvaluationCollector.phase("s", live, null, true)).isEqualTo(Collector.PHASE_DISABLED);
        assertThat(EvaluationCollector.phase("s", live, tpl, false)).isEqualTo(Collector.PHASE_MISSING_RM_CFG);
        assertThat(EvaluationCollector.phase("s", live, tpl, true)).isEqualTo(Collector.PHASE_ACTIVE);
    }

    @Test
    void sampleOnce_scopeWithCounters_writesCounterSnapshot() {
        // Given
        seedSnapshot(Map.of("t1", template("t1", "min_idle_pods", 1)),
            List.of(new RoutingScopeDef("s1", 0, "t1", "", null)));
        fixture.redis().opsForHash().putAll("{resource_manager}:resource:scope:s1:config",
            Map.of("min_idle_pods", "1"));
        evalState.bumpCounters("s1", Map.of("route_total", 7, "route_ok", 7));
        // When
        collector.sampleOnce();
        // Then
        List<Map<String, Object>> points = evalState.samples("s1", 0);
        assertThat(points).hasSize(1);
        assertThat(points.get(0).get("rt")).isEqualTo(7);                   // counters land in the sample
        assertThat(points.get(0).get("i")).isEqualTo(0);
        assertThat(points.get(0).get("p")).isEqualTo(0);
        assertThat(points.get(0).get("t")).isEqualTo((int) NOW.getEpochSecond());
        assertThat(points.get(0).keySet()).containsExactly(
            "t", "p", "i", "d", "s", "rt", "ef", "en", "ad", "ar", "rc", "dd");
    }
}
