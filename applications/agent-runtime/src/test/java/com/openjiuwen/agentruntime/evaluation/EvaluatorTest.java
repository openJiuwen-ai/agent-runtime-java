/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.AgentRuntimeConfig;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.Routing;
import com.openjiuwen.agentruntime.sessionmanager.RoutingScopeDef;
import com.openjiuwen.agentruntime.sessionmanager.RoutingSnapshot;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.agentruntime.sessionmanager.Template;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

/**
 * Port of tests/evaluation/test_evaluator.py: disabled / ok / error end to end + report shape and redaction.
 *
 * @since 2026-12-18
 */
class EvaluatorTest {
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00.123456Z");

    private RedisFixture fixture;
    private EvaluationState evalState;
    private EvaluationCollector collector;

    @BeforeEach
    void setUp() {
        fixture = RedisFixture.start();
        SessionState sm = new SessionState(fixture.redis(), RedisFixture.CONFIG);
        ResourceState rm = new ResourceState(fixture.redis(), RedisFixture.CONFIG);
        evalState = new EvaluationState(fixture.redis(), RedisFixture.CONFIG);
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", "t1");
        kwargs.put("scope_concurrency", 3);
        kwargs.put("pod_concurrency", 2);
        kwargs.put("min_idle_pods", 5);               // max_pods is derived: ceil(3/2)=2
        Template tpl = Template.fromKwargs(kwargs);
        RoutingScopeDef scope = new RoutingScopeDef("s1", 0, "t1", "", null);
        sm.writeRoutingSnapshot(Routing.snapshotToJson(new RoutingSnapshot(1, Map.of("t1", tpl), List.of(scope))));
        collector = new EvaluationCollector(evalState, sm, rm);
        // Through the single RM write point (also registers the scope index)
        rm.saveScopeConfig("s1", Map.of("min_idle_pods", "5"));
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    private Evaluator evaluator(LLMClient llm) {
        return evaluator(llm, collector);
    }

    private Evaluator evaluator(LLMClient llm, EvaluationCollector source) {
        return new Evaluator(new Evaluator.Dependencies(source, llm, evalState, AgentRuntimeConfig.defaults()),
            "test-instance", null, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** LLM stub returning a fixed result (Python subclass overriding analyze). */
    private static LLMClient stub(Function<Map<String, Object>, LLMResult> answer) {
        return new LLMClient("http://x", "", "m") {
            @Override
            public LLMResult analyze(Map<String, Object> promptPayload) {
                return answer.apply(promptPayload);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> report, String key) {
        return (Map<String, Object>) report.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> findings(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("findings");
    }

    @Test
    void evaluateOnce_llmDisabled_producesRuleReport() {
        // Given
        Evaluator evaluator = evaluator(new LLMClient());
        // When
        evaluator.evaluateOnce();
        // Then
        Map<String, Object> report = evalState.latestReport().orElseThrow();
        assertThat(section(report, "llm")).containsEntry("status", "disabled").containsEntry("model", "")
            .containsEntry("latency_ms", 0.0).containsEntry("error", "");
        assertThat(section(report, "summary")).containsEntry("active", 1).containsEntry("scopes_total", 1);
        // min_idle=5 > max_pods=ceil(3/2)=2 -> critical contradiction finding
        assertThat((Integer) section(section(report, "summary"), "by_severity").get("critical"))
            .isGreaterThanOrEqualTo(1);
        assertThat(findings(report)).anyMatch(f -> "S-CONTRADICTION-MIN-IDLE".equals(f.get("id")));
        assertThat((List<String>) report.get("caveats")).anyMatch(c -> c.contains("Claw Manager"));
        assertThat(evalState.listReports()).hasSize(1);
        assertThat(report.keySet()).containsExactly(
            "generated_at", "instance_id", "window_sec", "llm", "summary", "findings", "trend", "service", "caveats");
        assertThat(report.get("generated_at")).isEqualTo(1_797_588_000.123);
        assertThat(report.get("instance_id")).isEqualTo("test-instance");
        assertThat(report.get("window_sec")).isEqualTo(86400);
        assertThat(section(report, "service")).isEqualTo(
            Map.of("eval_interval", 300, "eval_sample_interval", 30, "pod_budget", 0));
        assertThat(section(section(report, "trend"), "s1")).isEqualTo(
            Map.of("pods", 0, "idle", 0, "session_count", 0, "points", List.of()));
    }

    @Test
    void evaluateOnce_llmOk_mergesAdditionalFindings() throws IOException {
        // Given
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("id", "LLM-1");
        extra.put("severity", "info");
        extra.put("target", Map.of("scope_id", "s1", "template_id", "t1"));
        extra.put("field", "scope_concurrency");
        extra.put("current", "3");
        extra.put("suggested", "6");
        extra.put("rationale", "by llm");
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("summary", "整体健康");
        answer.put("risk_notes", List.of("r"));
        answer.put("additional_findings", List.of(extra));
        answer.put("confidence", "medium");
        String good = new ObjectMapper().writeValueAsString(answer);
        List<Map<String, Object>> seen = new ArrayList<>();
        Evaluator evaluator = evaluator(stub(payload -> {
            seen.add(payload);
            return new LLMResult("ok", good, 1.04, "");
        }));
        // When
        evaluator.evaluateOnce();
        // Then
        Map<String, Object> report = evalState.latestReport().orElseThrow();
        assertThat(section(report, "llm")).containsEntry("status", "ok").containsEntry("model", "m")
            .containsEntry("latency_ms", 1.0).containsEntry("error", "");
        List<Map<String, Object>> llmExtra = findings(report).stream()
            .filter(f -> "llm".equals(f.get("source"))).toList();
        assertThat(llmExtra).isNotEmpty();
        assertThat(llmExtra.get(0)).containsEntry("field", "scope_concurrency").containsEntry("change_class", "B")
            .containsEntry("rebuild_cost", "即时生效,无重建").containsEntry("evidence", List.of());
        assertThat(section(report, "llm_analysis")).containsEntry("summary", "整体健康");
        // The summary counts the merged LLM findings too
        assertThat(section(report, "summary").get("findings_total")).isEqualTo(findings(report).size());
        // The prompt payload carries the scope view plus its trend aggregates
        @SuppressWarnings("unchecked")
        Map<String, Object> scope = ((List<Map<String, Object>>) seen.get(0).get("scopes")).get(0);
        assertThat(scope.keySet()).containsExactly("scope_id", "phase", "scope_concurrency", "pod_concurrency",
            "session_ttl", "pod_ttl", "min_idle_pods", "max_pods", "pods", "idle", "session_count", "trend");
        assertThat(scope).containsEntry("max_pods", 2).containsEntry("trend", List.of());
    }

    @Test
    void evaluateOnce_llmError_degradesToRuleReport() {
        // Given
        Evaluator evaluator = evaluator(stub(payload -> new LLMResult("error", "", 0.0, "HTTPError: 500")));
        // When
        evaluator.evaluateOnce();
        // Then
        Map<String, Object> report = evalState.latestReport().orElseThrow();
        assertThat(section(report, "llm")).containsEntry("status", "error");
        assertThat((String) section(report, "llm").get("error")).contains("500");
        assertThat(findings(report)).allMatch(f -> "rule".equals(f.get("source")));
        assertThat(report).doesNotContainKey("llm_analysis");
    }

    @Test
    void evaluateOnce_unparseableLlmOutput_degrades() {
        // Given
        Evaluator evaluator = evaluator(stub(payload -> new LLMResult("ok", "这不是JSON", 1.0, "")));
        // When
        evaluator.evaluateOnce();
        // Then
        Map<String, Object> report = evalState.latestReport().orElseThrow();
        assertThat(section(report, "llm")).containsEntry("status", "error");
        assertThat((String) section(report, "llm").get("error")).contains("parse failed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void evaluateOnce_credentialsInConfig_neverReachReport() throws Exception {
        // Given: the endpoint is unreachable (fake transport instead of a real network call)
        HttpClient transport = mock(HttpClient.class);
        when(transport.send(ArgumentMatchers.any(), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
            .thenThrow(new ConnectException("connection refused"));
        LLMClient llm = new LLMClient(LLMClient.builder().baseUrl("http://user:pass@llm.test/v1").model("m")
            .apiKey("SUPER-SECRET-KEY").transport(transport));
        Evaluator evaluator = evaluator(llm);
        // When
        evaluator.evaluateOnce();
        // Then
        Map<String, Object> report = evalState.latestReport().orElseThrow();
        String text = new ObjectMapper().writeValueAsString(report);
        assertThat(text).doesNotContain("SUPER-SECRET-KEY").doesNotContain("user:pass");
        assertThat(section(report, "llm")).containsEntry("status", "error");
        assertThat((String) section(report, "llm").get("error")).startsWith("ConnectError: ");
    }

    @Test
    void evaluateOnce_collectorFails_doesNotThrowNorWrite() {
        // Given
        EvaluationCollector boom = mock(EvaluationCollector.class);
        when(boom.scopeInventory()).thenThrow(new IllegalStateException("redis gone"));
        Evaluator evaluator = evaluator(new LLMClient(), boom);
        // When
        evaluator.evaluateOnce();                       // logged, never raised
        // Then
        assertThat(evalState.latestReport()).isEmpty();
    }

    @Test
    void evaluateOnce_samplesOlderThanWindow_stillReadLikePython() {
        // Given: a sample far older than the 24h window (t=1)
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("t", 1);
        sample.put("p", 2);
        sample.put("i", 1);
        sample.put("s", 1);
        evalState.addSample("s1", 1, sample);
        // When
        evaluator(new LLMClient()).evaluateOnce();
        // Then: Python now = to_int(time.time()) is 0 (str(float) is not an int literal), so the window
        // start is -86400 and the old sample is still part of the trend
        Map<String, Object> report = evalState.latestReport().orElseThrow();
        Map<String, Object> trend = section(section(report, "trend"), "s1");
        assertThat((List<?>) trend.get("points")).hasSize(1);
        assertThat(trend.get("pods")).isEqualTo(2);
    }

    @Test
    void trendSummary_samples_aggregatesLikePython() {
        // Given
        ScopeConfigView view = new ScopeConfigView("s1", "t1", null, 4, 2, 60, 300, 1, 2, "active", 1);
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("t", 1000 + i);
            s.put("s", i == 10 ? 6 : 1);
            s.put("i", 1);
            s.put("p", 2);
            s.put("ad", i < 300 ? 0 : 3);
            s.put("ar", i < 300 ? 0 : 1);
            s.put("ef", i);
            samples.add(s);
        }
        // When
        Map<String, Object> trend = Evaluator.trendSummary(view, samples, Map.of());
        // Then: step = 600 // 288 = 2 -> 300 points
        assertThat(trend.keySet()).containsExactly("pods", "idle", "session_count", "cold_start_ratio",
            "err_full_timeout", "err_queue_full", "saturation_peak", "points");
        assertThat((List<?>) trend.get("points")).hasSize(300);
        assertThat(trend.get("cold_start_ratio")).isEqualTo(0.75);
        assertThat(trend.get("err_full_timeout")).isEqualTo(599L);
        assertThat(trend.get("err_queue_full")).isEqualTo(0L);
        assertThat(trend.get("saturation_peak")).isEqualTo(1.5);
        assertThat(trend.get("pods")).isEqualTo(2);
    }

    @Test
    void summary_findings_countsBySeverityWithInfoFallback() {
        // Given
        List<ScopeConfigView> views = List.of(
            new ScopeConfigView("a", "t", null, 1, 1, 0, 0, 0, 1, "active", 0),
            new ScopeConfigView("b", "", null, 0, 1, 0, 0, 0, 0, "orphan_rm", 0));
        Map<String, Object> noSeverity = new LinkedHashMap<>();
        noSeverity.put("severity", null);
        List<Map<String, Object>> findings = List.of(Map.of("severity", "warn"), noSeverity,
            Map.of("severity", "odd"));
        // When
        Map<String, Object> summary = Evaluator.summary(views, findings);
        // Then
        assertThat(summary).containsEntry("scopes_total", 2).containsEntry("active", 1)
            .containsEntry("findings_total", 3);
        assertThat(section(summary, "by_severity")).containsExactly(
            Map.entry("info", 1), Map.entry("warn", 1), Map.entry("critical", 0), Map.entry("odd", 1));
    }
}
