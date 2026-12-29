/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.openjiuwen.agentruntime.AgentRuntimeConfig;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.sessionmanager.RoutingScopeDef;
import com.openjiuwen.agentruntime.sessionmanager.Template;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * Port of agent_runtime/evaluation/evaluator.py.
 *
 * <p>Evaluation orchestration (the {@code on_tick} of the sys_eval job): collect, run rules, run the LLM,
 * store the report in Redis.
 *
 * <p>The report is a <b>global view</b> (executed by a single replica of the leader-elected job; the
 * report lives in Redis so every replica reads the same copy through /visualization/evaluation, unlike
 * the per-instance endpoints).
 *
 * <p>Closed-loop boundary (red line): the report is read-only output and never touches the write path;
 * suggestions only target class B policy fields, and the caveats state the class A cost and the apply path
 * (human review, then Claw Manager config_sync).
 *
 * <p>One {@link #evaluateOnce()} = full rule evaluation (optionally overlaid with LLM analysis) + storing
 * the report.
 *
 * @since 2026-12-18
 */
public class Evaluator {

    /** Evaluation window: dynamic rules look back over 24h of samples (the bulk of the sample key TTL). */
    public static final int EVAL_WINDOW_SEC = 24 * 3600;

    private static final Logger LOG = LoggerFactory.getLogger(Evaluator.class);

    /** Rebuild cost of class B changes (Chinese, wire parity): "effective immediately, no rebuild". */
    private static final String REBUILD_COST_B = "即时生效,无重建";

    /**
     * Report caveats (Chinese, wire parity). 1: all suggestions are class B policy fields (effective
     * immediately, no Pod rebuild); class A (deploy subset) changes trigger a sunset rebuild of existing
     * Pods with a 409 CONFIG_SYNC_BUSY intermediate-state risk and are out of scope. 2: suggestions are
     * applied by Claw Manager through config_sync after human review; this service never changes config.
     */
    private static final List<String> CAVEATS = List.of(
            "建议均为 B 类策略字段(即时生效,无 Pod 重建);A 类(deploy "
                    + "子集)变更将触发存量 Pod 日落重建且有 409 CONFIG_SYNC_BUSY "
                    + "中间态风险,本报告不涉及",
            "建议经人工审阅后由 Claw Manager 经 config_sync 下发应用;"
                    + "本服务不自动改配置");

    private final EvaluationCollector collector;

    private final LLMClient llm;

    private final EvaluationState state;

    private final AgentRuntimeConfig arc;

    private final String instanceId;

    private final RuleThresholds thresholds;

    private final Clock clock;

    /**
     * Evaluator with default thresholds and the system UTC clock.
     *
     * @param collector scope inventory collector
     * @param llm LLM client
     * @param state evaluation Redis facade
     * @param arc service configuration
     * @param instanceId this replica's instance id
     */
    public Evaluator(EvaluationCollector collector, LLMClient llm, EvaluationState state,
            AgentRuntimeConfig arc, String instanceId) {
        this(new Dependencies(collector, llm, state, arc), instanceId, null, Clock.systemUTC());
    }

    /**
     * Full constructor.
     *
     * @param deps collaborators
     * @param instanceId this replica's instance id
     * @param thresholds rule thresholds, or null for the defaults
     * @param clock clock for timestamps
     */
    public Evaluator(Dependencies deps, String instanceId, RuleThresholds thresholds, Clock clock) {
        this.collector = deps.collector();
        this.llm = deps.llm();
        this.state = deps.state();
        this.arc = deps.arc();
        this.instanceId = instanceId;
        this.thresholds = thresholds != null ? thresholds : new RuleThresholds();
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Collaborators of the evaluator (Python keyword arguments).
     *
     * @param collector scope inventory collector
     * @param llm LLM client
     * @param state evaluation Redis facade
     * @param arc service configuration (AgentRuntimeConfig)
     */
    public record Dependencies(EvaluationCollector collector, LLMClient llm, EvaluationState state,
            AgentRuntimeConfig arc) {
    }

    // -------------------------------------------------------------- data views

    private Optional<ScopeConfigView> configView(Map<String, Object> row) {
        Object routingObj = row.get("routing");
        Object templateObj = row.get("template");
        if (routingObj == null || templateObj == null) {
            String phase = (String) required(row, "phase");
            if ("orphan_rm".equals(phase)) {
                // Orphan: no snapshot definition, report only the RM-side min_idle
                return Optional.of(new ScopeConfigView(
                        (String) required(row, "scope_id"), "",
                        null,
                        0, 1, 0,
                        0, 0, 0,
                        phase,
                        (int) Util.toInt(rmConfig(row).get("min_idle_pods"))));
            }
            return Optional.empty();
        }
        RoutingScopeDef routing = (RoutingScopeDef) routingObj;
        Template template = (Template) templateObj;
        return Optional.of(new ScopeConfigView(
                (String) required(row, "scope_id"),
                routing.templateId(),
                routing.expiresAt(),
                template.scopeConcurrency(),
                template.podConcurrency(),
                template.sessionTtl(),
                template.podTtl(),
                template.minIdlePods(),
                template.maxPods(),
                (String) required(row, "phase"),
                (int) Util.toInt(rmConfig(row).get("min_idle_pods"))));
    }

    private static Map<?, ?> rmConfig(Map<String, Object> row) {
        Object value = row.containsKey("rm_config") ? row.get("rm_config") : Map.of();
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        throw new IllegalStateException("rm_config is not a mapping: " + Llm.pyStr(value));
    }

    // -------------------------------------------------------------- main flow

    /**
     * sys_eval on_tick. Any failing sub-step is logged and never interrupts the job (the report may lack
     * the LLM section).
     */
    public void evaluateOnce() {
        long t0 = System.nanoTime();
        try {
            Map<String, Object> report = evaluate();
            state.writeReport(report);
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) report.get("summary");
            @SuppressWarnings("unchecked")
            Map<String, Object> bySeverity = (Map<String, Object>) summary.get("by_severity");
            @SuppressWarnings("unchecked")
            Map<String, Object> llmSection = (Map<String, Object>) report.get("llm");
            LOG.info("sys_eval report: findings={} critical={} llm={} duration_ms={}",
                    summary.get("findings_total"),
                    bySeverity.getOrDefault("critical", 0),
                    llmSection.get("status"),
                    String.format(Locale.ROOT, "%.0f", (System.nanoTime() - t0) / 1_000_000.0));
        } catch (Exception exc) {
            // Top-level boundary mirroring Python "except Exception": keep the job loop alive, retry next tick.
            LOG.error("sys_eval failed", exc);
        }
    }

    private Map<String, Object> evaluate() {
        List<Map<String, Object>> rows = collector.scopeInventory();
        ServiceView service = new ServiceView(arc.evalPodBudget());

        List<Finding> findings = new ArrayList<>();
        List<ScopeConfigView> views = new ArrayList<>();
        List<Map<String, Object>> viewRows = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Optional<ScopeConfigView> view = configView(row);
            if (view.isPresent()) {
                views.add(view.get());
                viewRows.add(row);
            }
        }
        findings.addAll(Rules.staticRules(views, service, thresholds, Util.utcNow(clock)));

        // Python: now = to_int(time.time()). to_int parses str(float), which is not an int literal, so it falls
        // back to 0 and the sample window starts at -86400 (in practice bounded by the 25h sample key TTL).
        // Kept as is for parity.
        long now = Util.toInt(nowSeconds());
        Map<String, Map<String, Object>> trendByScope = new LinkedHashMap<>();
        for (int i = 0; i < views.size(); i++) {
            ScopeConfigView view = views.get(i);
            List<Map<String, Object>> samples = state.samples(view.scopeId(), now - EVAL_WINDOW_SEC);
            findings.addAll(Rules.dynamicRules(view, samples, thresholds));
            trendByScope.put(view.scopeId(), trendSummary(view, samples, viewRows.get(i)));
        }

        List<Map<String, Object>> findingPayloads = new ArrayList<>();
        for (Finding finding : findings) {
            findingPayloads.add(finding.toPayload());
        }
        Map<String, Object> serviceSection = new LinkedHashMap<>();
        serviceSection.put("eval_interval", arc.evalInterval());
        serviceSection.put("eval_sample_interval", arc.evalSampleInterval());
        serviceSection.put("pod_budget", service.podBudget());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generated_at", Math.round(nowSeconds() * 1000.0) / 1000.0);
        report.put("instance_id", instanceId);
        report.put("window_sec", EVAL_WINDOW_SEC);
        report.put("llm", llmSection("disabled", "", 0.0, ""));
        report.put("summary", new LinkedHashMap<String, Object>());
        report.put("findings", findingPayloads);
        report.put("trend", trendByScope);
        report.put("service", serviceSection);
        report.put("caveats", CAVEATS);

        // ---- LLM overlay (only when enabled; on failure degrade to the pure rule report)
        if (llm.enabled()) {
            overlayLlm(report, views, trendByScope, findingPayloads);
        }

        report.put("summary", summary(views, findingPayloads));
        return report;
    }

    private void overlayLlm(Map<String, Object> report, List<ScopeConfigView> views,
            Map<String, Map<String, Object>> trendByScope, List<Map<String, Object>> findingPayloads) {
        List<Map<String, Object>> scopes = new ArrayList<>();
        for (ScopeConfigView v : views) {
            Map<String, Object> trend = trendByScope.get(v.scopeId());
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("scope_id", v.scopeId());
            scope.put("phase", v.phase());
            scope.put("scope_concurrency", v.scopeConcurrency());
            scope.put("pod_concurrency", v.podConcurrency());
            scope.put("session_ttl", v.sessionTtl());
            scope.put("pod_ttl", v.podTtl());
            scope.put("min_idle_pods", v.minIdlePods());
            scope.put("max_pods", v.maxPods());
            for (String key : List.of("pods", "idle", "session_count")) {
                scope.put(key, trend.get(key));
            }
            scope.put("trend", trend.containsKey("points") ? trend.get("points") : List.of());
            scopes.add(scope);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("service", report.get("service"));
        payload.put("scopes", scopes);
        payload.put("findings", findingPayloads);
        LLMResult result = llm.analyze(payload);
        double latency = Math.round(result.latencyMs() * 10.0) / 10.0;
        if (!"ok".equals(result.status())) {
            report.put("llm", llmSection("error", llm.model(), latency, result.error()));
            return;
        }
        Map<String, Object> analysis;
        try {
            analysis = Llm.parseLlmAnalysis(result.text());
        } catch (IllegalArgumentException exc) {
            report.put("llm", llmSection("error", llm.model(), latency, "parse failed: " + exc.getMessage()));
            return;
        }
        report.put("llm", llmSection("ok", llm.model(), latency, ""));
        report.put("llm_analysis", analysis);
        Object extras = analysis.getOrDefault("additional_findings", List.of());
        for (Object extraObj : (List<?>) extras) {
            Map<?, ?> extra = (Map<?, ?>) extraObj;
            Map<String, Object> findingPayload = new LinkedHashMap<>();
            findingPayload.put("id", required(extra, "id"));
            findingPayload.put("severity", required(extra, "severity"));
            findingPayload.put("source", "llm");
            findingPayload.put("target", required(extra, "target"));
            findingPayload.put("field", required(extra, "field"));
            findingPayload.put("current", required(extra, "current"));
            findingPayload.put("suggested", required(extra, "suggested"));
            findingPayload.put("rationale", required(extra, "rationale"));
            findingPayload.put("evidence", new ArrayList<>());
            findingPayload.put("change_class", "B");
            findingPayload.put("rebuild_cost", REBUILD_COST_B);
            findingPayloads.add(findingPayload);
        }
    }

    private static Map<String, Object> llmSection(String status, String model, double latencyMs, String error) {
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("status", status);
        section.put("model", model);
        section.put("latency_ms", latencyMs);
        section.put("error", error);
        return section;
    }

    private double nowSeconds() {
        return clock.millis() / 1000.0;
    }

    // -------------------------------------------------------------- aggregation

    /**
     * Per-scope trend aggregation (feeds the report trend section and the LLM prompt; compact).
     *
     * @param view scope config view
     * @param samples window samples in ascending order
     * @param row scope inventory row
     * @return the trend summary
     */
    static Map<String, Object> trendSummary(ScopeConfigView view, List<Map<String, Object>> samples,
            Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (samples.isEmpty()) {
            out.put("pods", row.getOrDefault("pods", 0));
            out.put("idle", row.getOrDefault("idle", 0));
            out.put("session_count", row.getOrDefault("session_count", 0));
            out.put("points", new ArrayList<>());
            return out;
        }
        int sc = Math.max(view.scopeConcurrency(), 1);
        Map<String, Object> last = samples.get(samples.size() - 1);
        Map<String, Object> firstSample = samples.get(0);
        // Point thinning: keep 1 of every N samples (24h@30s ~ 2880 -> 288 points)
        int step = Math.max(samples.size() / 288, 1);
        List<Map<String, Object>> points = new ArrayList<>();
        for (int i = 0; i < samples.size(); i += step) {
            Map<String, Object> s = samples.get(i);
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("t", required(s, "t"));
            point.put("s", s.getOrDefault("s", 0));
            point.put("i", s.getOrDefault("i", 0));
            point.put("p", s.getOrDefault("p", 0));
            points.add(point);
        }
        Number deployed = sub(last.getOrDefault("ad", 0), firstSample.getOrDefault("ad", 0));
        Number reused = sub(last.getOrDefault("ar", 0), firstSample.getOrDefault("ar", 0));
        Number denominator = max(add(deployed, reused), 1);
        Number peak = 0;
        boolean first = true;
        for (Map<String, Object> s : samples) {
            Number value = num(s.getOrDefault("s", 0));
            peak = first ? value : max(peak, value);
            first = false;
        }
        out.put("pods", last.getOrDefault("p", 0));
        out.put("idle", last.getOrDefault("i", 0));
        out.put("session_count", last.getOrDefault("s", 0));
        out.put("cold_start_ratio", deployed.doubleValue() / denominator.doubleValue());
        out.put("err_full_timeout", sub(last.getOrDefault("ef", 0), firstSample.getOrDefault("ef", 0)));
        out.put("err_queue_full", sub(last.getOrDefault("eq", 0), firstSample.getOrDefault("eq", 0)));
        out.put("saturation_peak", peak.doubleValue() / sc);
        out.put("points", points);
        return out;
    }

    /**
     * Report summary: scope counts and findings by severity.
     *
     * @param views scope views
     * @param findings finding payloads
     * @return the summary section
     */
    static Map<String, Object> summary(List<ScopeConfigView> views, List<Map<String, Object>> findings) {
        Map<String, Object> bySeverity = new LinkedHashMap<>();
        bySeverity.put("info", 0);
        bySeverity.put("warn", 0);
        bySeverity.put("critical", 0);
        for (Map<String, Object> f : findings) {
            String sev = Llm.pyStr(Llm.or(f.get("severity"), "info"));
            bySeverity.merge(sev, 1, (a, b) -> ((Integer) a) + ((Integer) b));
        }
        long active = views.stream().filter(v -> "active".equals(v.phase())).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scopes_total", views.size());
        out.put("active", (int) active);
        out.put("findings_total", findings.size());
        out.put("by_severity", bySeverity);
        return out;
    }

    // -------------------------------------------------------------- numeric helpers (Python int/float)

    private static Object required(Map<?, ?> map, String key) {
        if (!map.containsKey(key)) {
            throw new NoSuchElementException("KeyError: '" + key + "'");
        }
        return map.get(key);
    }

    private static Number num(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        throw new IllegalStateException("TypeError: unsupported operand type: " + Llm.pyStr(value));
    }

    private static boolean isFloat(Number n) {
        return n instanceof Double || n instanceof Float || n instanceof BigDecimal;
    }

    private static Number sub(Object a, Object b) {
        Number x = num(a);
        Number y = num(b);
        if (isFloat(x) || isFloat(y)) {
            return x.doubleValue() - y.doubleValue();
        }
        if (x instanceof BigInteger || y instanceof BigInteger) {
            return new BigInteger(x.toString()).subtract(new BigInteger(y.toString()));
        }
        return x.longValue() - y.longValue();
    }

    private static Number add(Number x, Number y) {
        if (isFloat(x) || isFloat(y)) {
            return x.doubleValue() + y.doubleValue();
        }
        if (x instanceof BigInteger || y instanceof BigInteger) {
            return new BigInteger(x.toString()).add(new BigInteger(y.toString()));
        }
        return x.longValue() + y.longValue();
    }

    /** Python {@code max(a, b)}: returns the first argument on ties. */
    private static Number max(Number a, Number b) {
        return compare(b, a) > 0 ? b : a;
    }

    private static int compare(Number a, Number b) {
        if (isFloat(a) || isFloat(b)) {
            return Double.compare(a.doubleValue(), b.doubleValue());
        }
        return new BigInteger(a.toString()).compareTo(new BigInteger(b.toString()));
    }
}
