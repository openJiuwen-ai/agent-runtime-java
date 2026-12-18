/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.AppHarness.envelope;
import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Port of tests/integration/test_visualization_api.py plus unit checks of {@code redact()}.
 *
 * <p>Diagnostics endpoints ({@code /visualization/*}) smoke over the whole local mode chain (in-process Redis +
 * SQLite + fake K8s): overview (with job counters), session / scope / scopes state reads (with the 2026-09
 * capacity gate fields), config redaction, stats / recent_errors counters and the per-scope aggregate section,
 * history / evaluation (self-evaluation data layer, driven directly through sample/evaluate_once) and 503 while
 * the system context is not ready.
 *
 * @since 2026-12-18
 */
class VisualizationApiTest {
    private static final String SECRET = "SUPERSECRET-KUBECONFIG";

    /** Seeded catch-all scope id. */
    private static final String SCOPE_ID = "scope-debug";

    @TempDir
    Path tmp;

    private AppHarness client(Map<String, String> extra) {
        return AppHarness.local(tmp.resolve("debug.db"), extra);
    }

    private static Map<String, Object> template() {
        return map("template_id", "tpl-debug", "agent_image", "agentserver:debug", "namespace", "default",
            "scope_concurrency", 3, "pod_concurrency", 2, "session_ttl", 60, "pod_ttl", 300, "min_idle_pods", 0,
            "kubeconfig", SECRET);
    }

    /** config_sync full push of template + catch-all scope, then route one session. */
    private static void seedAndRoute(AppHarness client) {
        AppHarness.Response synced = client.post("config_sync", envelope("config_sync", null,
            IntegrationRuntime.splitSyncPayload(List.of(template()),
                List.of(IntegrationRuntime.scope(SCOPE_ID, 0, "tpl-debug", "")))));
        assertThat(synced.status()).as(synced.text()).isEqualTo(200);
        AppHarness.Response resp = client.post("route", envelope("route", "sess-debug", null));
        assertThat(resp.status()).as(resp.text()).isEqualTo(200);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sub(Map<String, Object> body, String key) {
        return (Map<String, Object>) body.get(key);
    }

    private static double num(Object value) {
        return ((Number) value).doubleValue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void overview_started_reportsJobsAndConfig() {
        try (AppHarness client = client(Map.of())) {
            // When
            AppHarness.Response resp = client.get("/visualization/overview");
            // Then
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            Map<String, Object> body = resp.json();
            assertThat(body).containsEntry("ok", true).containsEntry("mode", "local")
                .containsEntry("instance_id", client.sysctx().instanceId());
            assertThat(body.get("readiness")).isInstanceOf(Map.class);
            // Every background job of _build_jobs: 5 orchestration jobs + sys_sample/sys_eval + periodic_refresh
            // (the Python test still says 7; main.py registers periodic_refresh as the 8th job)
            List<Map<String, Object>> jobs = (List<Map<String, Object>>) body.get("jobs");
            assertThat(jobs).hasSize(8);
            assertThat(jobs).extracting(j -> j.get("name")).contains("sys_sample", "sys_eval", "periodic_refresh");
            for (Map<String, Object> job : jobs) {
                assertThat(num(job.get("interval_sec"))).isGreaterThanOrEqualTo(1);
                assertThat(job).containsKeys("tick_timeout_sec", "ticks", "ok_ticks", "leader");
            }
            Map<String, Object> cfg = sub(body, "config");
            assertThat(num(cfg.get("eval_sample_interval"))).isGreaterThanOrEqualTo(5);
            assertThat(num(cfg.get("eval_interval"))).isGreaterThanOrEqualTo(30);
            assertThat(cfg).containsEntry("eval_llm_enabled", false).containsEntry("eval_pod_budget", 0);
        }
    }

    @Test
    void overview_kubeconfigSet_redacted() {
        try (AppHarness client = client(Map.of("AGENT_RUNTIME_KUBECONFIG", "/super/secret/kube/path"))) {
            // When
            Map<String, Object> body = client.get("/visualization/overview").json();
            // Then
            assertThat(sub(body, "config")).containsEntry("kubeconfig", "***");
        }
    }

    @Test
    void session_foundUnknownMissing_200Or404Or400() {
        try (AppHarness client = client(Map.of())) {
            // Given
            seedAndRoute(client);
            // When
            AppHarness.Response resp = client.get("/visualization/session?session_id=sess-debug");
            // Then
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            Map<String, Object> body = resp.json();
            assertThat(sub(body, "session")).containsEntry("scope_id", SCOPE_ID);
            assertThat((String) sub(body, "session").get("pod_id")).isNotEmpty();
            assertThat(num(body.get("ttl_remaining_s"))).isGreaterThanOrEqualTo(0);
            assertThat((String) sub(body, "pod").get("sse_url")).isNotEmpty();
            // unknown session -> 404; missing parameter -> 400
            AppHarness.Response unknown = client.get("/visualization/session?session_id=nope");
            assertThat(unknown.status()).isEqualTo(404);
            assertThat(unknown.json()).isEqualTo(map("ok", false, "detail", "session not found: nope"));
            AppHarness.Response missing = client.get("/visualization/session");
            assertThat(missing.status()).isEqualTo(400);
            assertThat(missing.json()).isEqualTo(map("ok", false, "detail", "session_id is required"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void scopeAndScopes_seeded_capacityGateAndRedaction() {
        try (AppHarness client = client(Map.of())) {
            // Given
            seedAndRoute(client);
            // When
            AppHarness.Response resp = client.get("/visualization/scope?scope_id=" + SCOPE_ID);
            // Then
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            Map<String, Object> body = resp.json();
            Map<String, Object> rm = sub(body, "rm");
            assertThat(num(rm.get("pod_count"))).isGreaterThanOrEqualTo(1);
            assertThat(num(rm.get("total_pods"))).isGreaterThanOrEqualTo(1);
            List<Map<String, Object>> pods = (List<Map<String, Object>>) rm.get("pods");
            assertThat(pods).as("per-pod details").isNotEmpty();
            assertThat((String) pods.get(0).get("pod_id")).isNotEmpty();
            assertThat(pods.get(0)).containsKey("phase");
            assertThat(num(sub(body, "sm").get("session_count"))).isGreaterThanOrEqualTo(1);
            // the pod_spec_json of scope_config is redacted
            assertThat(resp.text()).doesNotContain(SECRET);
            // 2026-09 capacity gate: SM policy and derivation chain visible per scope
            assertThat(body).containsEntry("phase", "active");
            Map<String, Object> capacity = sub(sub(body, "sm"), "capacity");
            assertThat(capacity).containsEntry("template_id", "tpl-debug").containsEntry("scope_concurrency", 3)
                .containsEntry("max_pods", 2);
            assertThat(capacity.get("session_utilization")).isNotNull();
            assertThat(num(capacity.get("route_budget_sec"))).isGreaterThan(0);

            assertThat(client.get("/visualization/scope?scope_id=noscope").status()).isEqualTo(404);
            assertThat(client.get("/visualization/scope").status()).isEqualTo(400);

            AppHarness.Response listed = client.get("/visualization/scopes");
            assertThat(listed.status()).isEqualTo(200);
            Map<String, Object> row = ((List<Map<String, Object>>) listed.json().get("scopes")).stream()
                .filter(s -> SCOPE_ID.equals(s.get("scope_id"))).findFirst().orElseThrow();
            assertThat(num(row.get("pods"))).isGreaterThanOrEqualTo(1);
            assertThat(row).containsEntry("phase", "active").containsEntry("template_id", "tpl-debug")
                .containsEntry("scope_concurrency", 3).containsEntry("max_pods", 2);
            assertThat(num(row.get("session_count"))).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void config_seeded_redactsKubeconfig() {
        try (AppHarness client = client(Map.of())) {
            // Given
            seedAndRoute(client);
            // When
            AppHarness.Response resp = client.get("/visualization/config");
            // Then
            assertThat(resp.status()).isEqualTo(200);
            assertThat(resp.text()).doesNotContain(SECRET);
            Map<String, Object> body = resp.json();
            Map<String, Object> tpl = ((List<Map<String, Object>>) body.get("templates")).stream()
                .filter(t -> "tpl-debug".equals(t.get("template_id"))).findFirst().orElseThrow();
            assertThat(tpl).containsEntry("kubeconfig", "***");
            assertThat((List<Map<String, Object>>) body.get("routing_scopes"))
                .anyMatch(s -> SCOPE_ID.equals(s.get("scope_id")) && "".equals(s.get("routing_rules")));
            assertThat(sub(body, "routing_snapshot")).containsEntry("exists", true);
            assertThat(num(sub(body, "routing_snapshot").get("scope_count"))).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsAndRecentErrors_failedRoute_counted() {
        try (AppHarness client = client(Map.of())) {
            // Given one failed route (empty session_id -> VALIDATION 400) counted by the registry
            AppHarness.Response resp = client.post("route", envelope("route", "", null));
            assertThat(resp.status()).isEqualTo(400);
            // When
            Map<String, Object> stats = client.get("/visualization/stats").json();
            // Then
            assertThat(stats).containsEntry("ok", true);
            Map<String, Object> endpoint = sub(sub(stats, "endpoints"), "route");
            assertThat(num(endpoint.get("error"))).isGreaterThanOrEqualTo(1);
            assertThat(num(sub(endpoint, "by_error_code").get("VALIDATION"))).isGreaterThanOrEqualTo(1);
            assertThat(num(endpoint.get("total"))).isGreaterThanOrEqualTo(1);

            List<Map<String, Object>> errors = (List<Map<String, Object>>) client.get("/visualization/recent_errors")
                .json().get("errors");
            assertThat(errors).isNotEmpty();
            assertThat(errors.get(0)).containsEntry("error_code", "VALIDATION");
            assertThat((String) errors.get(0).get("request_id")).isNotEmpty();
        }
    }

    @Test
    void overview_sysctxNotRunning_503() {
        try (AppHarness client = client(Map.of())) {
            // Given the system context is not running (Python: lifespan not entered -> no sysctx)
            client.sysctx().stop();
            // When
            AppHarness.Response resp = client.get("/visualization/overview");
            // Then: 503 JSON (mirrors healthz)
            assertThat(resp.status()).isEqualTo(503);
            assertThat(resp.json()).isEqualTo(map("ok", false, "detail", "sysctx not ready"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void historyEvaluationAndScopeStats_drivenTicks_globalView() {
        try (AppHarness client = AppHarness.local(tmp.resolve("eval.db"), Map.of())) {
            OrchestratorSystemContext sysctx = client.sysctx();
            seedAndRoute(client);

            // evaluation: no report yet is the normal state (interval not reached), not a 404
            AppHarness.Response resp = client.get("/visualization/evaluation");
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            assertThat(resp.json()).containsEntry("latest", null).containsEntry("history", List.of());

            // per-scope counters: after the flush they are visible globally in stats.scopes
            sysctx.flushTelemetryOnce();
            Map<String, Object> stats = client.get("/visualization/stats").json();
            Map<String, Object> counters = (Map<String, Object>) sub(stats, "scopes")
                .getOrDefault(SCOPE_ID, Map.of());
            assertThat(num(counters.getOrDefault("route_total", 0))).isGreaterThanOrEqualTo(1);
            assertThat(num(counters.getOrDefault("route_ok", 0))).isGreaterThanOrEqualTo(1);

            // history: one sampling round -> readable inside the window
            sysctx.evalCollector().sampleOnce();
            resp = client.get("/visualization/history?scope_id=" + SCOPE_ID);
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            Map<String, Object> hist = resp.json();
            assertThat(hist).containsEntry("scope_id", SCOPE_ID);
            List<Map<String, Object>> points = (List<Map<String, Object>>) hist.get("points");
            assertThat(points).as("data points inside the window after sampling").isNotEmpty();
            assertThat(num(points.get(0).get("s"))).isGreaterThanOrEqualTo(1);
            assertThat(num(sub(hist, "counters_current").getOrDefault("route_total", 0))).isGreaterThanOrEqualTo(1);
            assertThat(client.get("/visualization/history").status()).isEqualTo(400);

            // evaluation: one evaluation round -> report in Redis, readable from any replica
            sysctx.evaluator().evaluateOnce();
            resp = client.get("/visualization/evaluation");
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            Map<String, Object> body = resp.json();
            Map<String, Object> latest = sub(body, "latest");
            assertThat(latest).isNotNull();
            assertThat(sub(latest, "llm")).containsEntry("status", "disabled");
            assertThat(latest.get("findings")).isInstanceOf(List.class);
            assertThat(num(sub(latest, "summary").get("scopes_total"))).isGreaterThanOrEqualTo(1);
            assertThat(num(sub(latest, "summary").get("active"))).isGreaterThanOrEqualTo(1);
            assertThat((List<String>) latest.get("caveats")).anyMatch(c -> c.contains("Claw Manager"));
            List<Map<String, Object>> history = (List<Map<String, Object>>) body.get("history");
            assertThat(history).as("slimmed history entries").isNotEmpty();
            assertThat(history.get(0)).doesNotContainKey("findings");
        }
    }

    @Test
    void history_windowAndLimitParams_clampedLikePython() {
        try (AppHarness client = client(Map.of())) {
            // window_sec below the floor / not an int -> clamped / default (Python int() + max/min)
            assertThat(client.get("/visualization/history?scope_id=s&window_sec=5").json())
                .containsEntry("window_sec", 60);
            assertThat(client.get("/visualization/history?scope_id=s&window_sec=abc").json())
                .containsEntry("window_sec", 3600);
            assertThat(client.get("/visualization/history?scope_id=s&window_sec=999999").json())
                .containsEntry("window_sec", 86400);
            assertThat(client.get("/visualization/history?scope_id=s&window_sec=%20120%20").json())
                .containsEntry("window_sec", 120);
        }
    }

    // ---------------------------------------------------------------- redact()

    @Test
    void redact_secretKeysAndUrls_masked() {
        // Given
        Map<String, Object> value = map("password", "p", "api_key", "", "nested", map("Token", "t"),
            "redis_url", "redis://u:p@h:6379/2", "plain", "x", "none_secret", null);
        // When
        Object out = VisualizationApi.redact(value);
        // Then: empty/None sensitive values are kept as they are
        assertThat(out).isEqualTo(map("password", "***", "api_key", "", "nested", map("Token", "***"),
            "redis_url", "redis://***@h:6379/2", "plain", "x", "none_secret", null));
    }

    @Test
    void redact_jsonString_redactedInsideAndDumpedPythonStyle() {
        // Given a nested JSON document (pod_spec_json)
        String json = "{\"kubeconfig\": \"k\", \"image\": \"a:1\", \"n\": 1.0}";
        // When
        Object out = VisualizationApi.redact(json);
        // Then: json.dumps(ensure_ascii=False) separators
        assertThat(out).isEqualTo("{\"kubeconfig\": \"***\", \"image\": \"a:1\", \"n\": 1.0}");
    }

    @Test
    void redact_depthExhausted_maskedWhole() {
        // Given / When / Then
        assertThat(VisualizationApi.redact(map("a", "b"), 0)).isEqualTo("***");
        assertThat(VisualizationApi.redact(map("a", map("b", "c")), 2)).isEqualTo(map("a", map("b", "***")));
        assertThat(VisualizationApi.redact("[not json")).isEqualTo("[not json");
    }
}
