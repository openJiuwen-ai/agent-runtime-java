/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Port of the pure-function part of tests/evaluation/test_llm.py (parse degradation / whitelist / prompt guard).
 *
 * @since 2026-12-18
 */
class LlmTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Map<String, Object> goodAnswer() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("id", "LLM-1");
        extra.put("severity", "warn");
        extra.put("target", Map.of("scope_id", "s1", "template_id", "t1"));
        extra.put("field", "scope_concurrency");
        extra.put("current", "3");
        extra.put("suggested", "6");
        extra.put("rationale", "x");
        Map<String, Object> good = new LinkedHashMap<>();
        good.put("summary", "健康");
        good.put("risk_notes", List.of("r1"));
        good.put("additional_findings", List.of(extra));
        good.put("confidence", "high");
        return good;
    }

    @Test
    void parseLlmAnalysis_fencedAndBareJson_parsed() throws IOException {
        // Given
        String bare = JSON.writeValueAsString(goodAnswer());
        String fenced = "```json\n" + bare + "\n```";
        // When / Then
        assertThat(Llm.parseLlmAnalysis(fenced).get("confidence")).isEqualTo("high");
        Map<String, Object> out = Llm.parseLlmAnalysis(bare);
        assertThat(out.get("summary")).isEqualTo("健康");
        assertThat(out.keySet()).containsExactly("summary", "risk_notes", "confidence", "additional_findings");
        assertThat(out.get("additional_findings")).isEqualTo(List.of(Map.of(
            "id", "LLM-1", "severity", "warn", "target", Map.of("scope_id", "s1", "template_id", "t1"),
            "field", "scope_concurrency", "current", "3", "suggested", "6", "rationale", "x")));
    }

    @Test
    void parseLlmAnalysis_garbage_raises() {
        // Given / When / Then
        assertThatThrownBy(() -> Llm.parseLlmAnalysis("我认为系统很健康,无需修改。"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("llm output is not a JSON object");
        assertThatThrownBy(() -> Llm.parseLlmAnalysis("[1,2,3]")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Llm.parseLlmAnalysis("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Llm.parseLlmAnalysis(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Llm.parseLlmAnalysis("{\"summary\": \"x\"} trailing"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("llm output not parseable: ");
    }

    @Test
    void parseLlmAnalysis_outOfWhitelistField_dropsWholeItem() throws IOException {
        // Given
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("summary", "s");
        bad.put("additional_findings", List.of(
            Map.of("id", "L1", "severity", "warn", "field", "agent_image", "target", Map.of(), "rationale", "换镜像"),
            Map.of("id", "L2", "severity", "warn", "field", "min_idle_pods", "target", Map.of("scope_id", "s1"),
                "rationale", "ok")));
        // When
        Map<String, Object> out = Llm.parseLlmAnalysis(JSON.writeValueAsString(bad));
        // Then: agent_image (class A) dropped entirely
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) out.get("additional_findings");
        assertThat(findings).extracting(f -> f.get("field")).containsExactly("min_idle_pods");
        assertThat(findings.get(0).get("target")).isEqualTo(Map.of("scope_id", "s1", "template_id", ""));
        assertThat(out.get("confidence")).isEqualTo("low");
        assertThat(out.get("risk_notes")).isEqualTo(List.of());
    }

    @Test
    void parseLlmAnalysis_unknownSeverity_fallsBackToInfo() throws IOException {
        // Given
        Map<String, Object> data = Map.of("summary", "s", "additional_findings", List.of(Map.of(
            "id", "L", "severity", "apocalyptic", "field", "pod_ttl", "target", Map.of(), "rationale", "r")));
        // When
        Map<String, Object> out = Llm.parseLlmAnalysis(JSON.writeValueAsString(data));
        // Then
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) out.get("additional_findings");
        assertThat(findings.get(0).get("severity")).isEqualTo("info");
    }

    @Test
    void parseLlmAnalysis_limits_truncateLikePythonSlices() throws IOException {
        // Given
        List<Object> notes = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            notes.add("n".repeat(400));
        }
        notes.add(1, 42);                                // non-strings are skipped
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("field", "pod_ttl");
        item.put("id", "x".repeat(100));
        item.put("rationale", "r".repeat(600));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("summary", "😀".repeat(1200));
        data.put("risk_notes", notes);
        data.put("confidence", 5);
        data.put("additional_findings", List.of(item, "not-a-dict"));
        // When
        Map<String, Object> out = Llm.parseLlmAnalysis(JSON.writeValueAsString(data));
        // Then
        String summary = (String) out.get("summary");
        assertThat(summary.codePointCount(0, summary.length())).isEqualTo(1000);
        @SuppressWarnings("unchecked")
        List<String> risk = (List<String>) out.get("risk_notes");
        assertThat(risk).hasSize(10).allMatch(n -> n.length() == 300);
        assertThat(out.get("confidence")).isEqualTo("low");
        @SuppressWarnings("unchecked")
        Map<String, Object> f = ((List<Map<String, Object>>) out.get("additional_findings")).get(0);
        assertThat(((String) f.get("id"))).hasSize(80);
        assertThat(((String) f.get("rationale"))).hasSize(500);
        assertThat(f.get("severity")).isEqualTo("info");
        assertThat(f.get("current")).isEqualTo("");
    }

    @Test
    void parseLlmAnalysis_missingId_defaultsToLlmAdvice() {
        // Given / When
        Map<String, Object> out = Llm.parseLlmAnalysis("{\"additional_findings\":[{\"field\":\"pod_ttl\"}]}");
        // Then
        @SuppressWarnings("unchecked")
        Map<String, Object> f = ((List<Map<String, Object>>) out.get("additional_findings")).get(0);
        assertThat(f.get("id")).isEqualTo("LLM-ADVICE");
        assertThat(out.get("summary")).isEqualTo("");
    }

    @Test
    void buildPrompt_whitelistAndTruncation() {
        // Given
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("scope_id", "s1");
        scope.put("phase", "active");
        scope.put("scope_concurrency", 3);
        scope.put("kubeconfig", "SECRET");
        scope.put("agent_env", Map.of("A", "1"));
        scope.put("trend", List.of(1, 2, 3));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("service", Map.of("scope_full_timeout", 30, "evil", "x"));
        payload.put("scopes", List.of(scope));
        payload.put("findings", List.of(Map.of("id", "S-1")));
        // When
        Map<String, Object> out = Llm.buildPrompt(payload);
        // Then
        String text = Llm.dumps(out);
        assertThat(text).doesNotContain("SECRET").doesNotContain("agent_env").doesNotContain("evil")
            .doesNotContain("kubeconfig");
        assertThat(out).doesNotContainKey("_truncated");
        // Size guard: above the limit every trend is cut to its latest point
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("scope_id", "s" + i);
            List<Object> trend = new ArrayList<>();
            for (int j = 0; j < 100; j++) {
                trend.add(Map.of("s", j));
            }
            s.put("trend", trend);
            s.put("scope_concurrency", 3);
            many.add(s);
        }
        payload.put("scopes", many);
        out = Llm.buildPrompt(payload);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scopes = (List<Map<String, Object>>) out.get("scopes");
        assertThat(scopes).allMatch(s -> ((List<?>) s.getOrDefault("trend", List.of())).size() <= 1);
        assertThat(scopes.get(0).get("trend")).isEqualTo(List.of(Map.of("s", 99)));
        assertThat(out.get("_truncated")).isEqualTo(true);
    }

    @Test
    void systemPrompt_listsSortedPolicyFields() {
        // Given / When / Then: ", ".join(sorted(_ALLOWED_FIELDS))
        assertThat(Llm.SYSTEM_PROMPT).contains(
            "min_idle_pods, pod_concurrency, pod_ttl, scope_concurrency, session_ttl;");
        assertThat(Llm.ALLOWED_FIELDS).isEqualTo(Rules.POLICY_FIELD_WHITELIST);
    }
}
