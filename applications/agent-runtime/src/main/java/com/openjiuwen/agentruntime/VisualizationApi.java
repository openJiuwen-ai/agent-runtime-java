/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.agentruntime.evaluation.EvaluationCollector;
import com.openjiuwen.agentruntime.evaluation.EvaluationState;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStore;
import com.openjiuwen.agentruntime.sessionmanager.RoutingScopeDef;
import com.openjiuwen.agentruntime.sessionmanager.RoutingSnapshot;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.agentruntime.sessionmanager.Template;
import com.openjiuwen.runtime.service.ServiceConfig;

/**
 * Port of agent_runtime/visualization_api.py.
 *
 * <p>Read-only visualization endpoints ({@code GET /visualization/*}, bare routes like {@code /healthz},
 * outside the {@code /api/session} prefix). The prefix was renamed from {@code /debug} in 2026-08 (desensitised
 * public name, zero behaviour change).
 *
 * <p>Used for troubleshooting: instance / dependency / background-job overview, the Redis state of one session
 * and of one scope pool, DB configuration, in-process request statistics and recent errors, per-scope history
 * trend samples and the system evaluation report (the last two and the {@code stats.scopes} section are the
 * 2026-09 self-evaluation data layer views; they read Redis and have a global view). Everything is
 * <b>read-only</b>: no Redis/DB/K8s state is written.
 *
 * <p>Access control: open by default (same as the business endpoints, relying on the network boundary - the
 * Service ClusterIP is only reachable inside the cluster). Output is redacted for secrets ({@link #redact}:
 * sensitive keys become {@code "***"}, URLs lose their userinfo).
 *
 * <p>Query parameters are always read from the raw request (never declared as handler parameters), so a
 * missing parameter never turns into a framework 400. When several values are given, the last one wins
 * (Starlette {@code QueryParams.get}).
 *
 * <p>Behind a multi-replica load balancer the answer comes from whichever instance was hit - responses carry
 * {@code instance_id} to identify the responder; to look at a given replica connect to its Pod IP directly.
 */
@RestController
public class VisualizationApi {

    /** {@link #redact}: a key (lower-cased) containing one of these markers has its value masked. */
    public static final List<String> SECRET_KEY_MARKERS = List.of(
        "password", "secret", "token", "kubeconfig", "credential", "api_key");

    private static final Logger LOG = LoggerFactory.getLogger(VisualizationApi.class);

    private static final String REDACTED = "***";

    private static final Pattern URL_CRED_RE = Pattern.compile("(?<=//)[^/@:]+:[^/@]+@");

    private static final Pattern PY_INT_RE = Pattern.compile("[+-]?\\p{Nd}+(?:_\\p{Nd}+)*");

    private static final int DEFAULT_MAX_DEPTH = 6;

    private static final int REPR_MAX = 200;

    private static final int DETAIL_MAX = 300;

    /** Route total budget margin added to ready_timeout (orchestrator.py ROUTE_BUDGET_MARGIN_SEC). */
    private static final double ROUTE_BUDGET_MARGIN_SEC = 10.0;

    /** JSON parser with the leniency of Python {@code json.loads} (NaN/Infinity, no trailing data). */
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    private final ObjectProvider<OrchestratorSystemContext> sysctxProvider;

    private final MetricsRegistry metrics;

    private final SessionState smState;

    private final ResourceState rmState;

    private final EvaluationState evalState;

    private final EvaluationCollector evalCollector;

    private final Clock clock;

    /**
     * Creates the controller (Python {@code register_visualization_api(app, registry=registry)}).
     *
     * <p>The Python code reaches the Redis state through {@code sysctx.sm_sweeper.state},
     * {@code sysctx.rm_sweeper.state}, {@code sysctx.eval_state} and {@code sysctx.eval_collector}; these are
     * stateless Redis views that are Spring beans here, so they are injected directly. The system context is
     * looked up lazily so the endpoints answer 503 until it has started.
     *
     * @param sysctxProvider lazy lookup of the system context (Python {@code app.state.sysctx})
     * @param metrics in-process request metrics registry (Python {@code app.state.metrics})
     * @param smState session manager Redis state
     * @param rmState resource manager Redis state
     * @param evalState evaluation Redis state
     * @param evalCollector evaluation collector (scope inventory)
     * @param clock wall clock
     */
    public VisualizationApi(
            ObjectProvider<OrchestratorSystemContext> sysctxProvider,
            MetricsRegistry metrics,
            SessionState smState,
            ResourceState rmState,
            EvaluationState evalState,
            EvaluationCollector evalCollector,
            Clock clock) {
        this.sysctxProvider = sysctxProvider;
        this.metrics = metrics;
        this.smState = smState;
        this.rmState = rmState;
        this.evalState = evalState;
        this.evalCollector = evalCollector;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- redaction

    /**
     * Masks the userinfo credentials of a URL: {@code redis://u:p@h/2 -> redis://***@h/2}.
     *
     * @param url the URL text
     * @return the redacted text
     */
    private static String redactUrl(String url) {
        return URL_CRED_RE.matcher(url).replaceAll(Matcher.quoteReplacement(REDACTED + "@"));
    }

    /**
     * Recursive redaction with the default depth of 6.
     *
     * @param value any value
     * @return the redacted value
     * @see #redact(Object, int)
     */
    public static Object redact(Object value) {
        return redact(value, DEFAULT_MAX_DEPTH);
    }

    /**
     * Recursive redaction: sensitive key values become {@code "***"}; URL values lose their credentials; JSON
     * strings are redacted inside; everything else is returned unchanged.
     *
     * @param value any value
     * @param maxDepth remaining depth; at 0 the whole value becomes {@code "***"}
     * @return the redacted value (maps become ordered maps, collections become lists)
     */
    public static Object redact(Object value, int maxDepth) {
        if (maxDepth <= 0) {
            return REDACTED;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object v = entry.getValue();
                if (isSecretKey(key)) {
                    out.put(key, v != null && !"".equals(v) ? REDACTED : v);
                } else {
                    out.put(key, redact(v, maxDepth - 1));
                }
            }
            return out;
        }
        if (value instanceof Collection<?> items) {
            List<Object> out = new ArrayList<>(items.size());
            for (Object item : items) {
                out.add(redact(item, maxDepth - 1));
            }
            return out;
        }
        if (value instanceof Object[] items) {
            List<Object> out = new ArrayList<>(items.length);
            for (Object item : items) {
                out.add(redact(item, maxDepth - 1));
            }
            return out;
        }
        if (value instanceof String text) {
            return redactString(text, maxDepth);
        }
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        return truncate(String.valueOf(value), REPR_MAX);
    }

    private static boolean isSecretKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String marker : SECRET_KEY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String redactString(String value, int maxDepth) {
        if (value.contains("://")) {
            return redactUrl(value);
        }
        // Nested JSON strings (such as pod_spec_json or the template JSON in the resolve cache)
        if (value.startsWith("{") || value.startsWith("[")) {
            Object parsed;
            try {
                parsed = JSON.readValue(value, Object.class);
            } catch (JsonProcessingException exc) {
                // Python: json.loads raised ValueError -> keep the original text.
                LOG.trace("visualization redact: not a JSON document, kept verbatim: {}", exc.getOriginalMessage());
                return value;
            }
            return pyJsonDumps(redact(parsed, maxDepth - 1));
        }
        return value;
    }

    // ---------------------------------------------------------------- helpers

    private static int clampLimit(HttpServletRequest request, int defaultValue, int lo, int hi) {
        String raw = queryParam(request, "limit");
        Optional<BigInteger> parsed = pyInt(raw == null ? "" : raw);
        if (parsed.isEmpty()) {
            return defaultValue;
        }
        return clamp(parsed.get(), lo, hi);
    }

    private static int clamp(BigInteger value, int lo, int hi) {
        BigInteger bounded = value.min(BigInteger.valueOf(hi)).max(BigInteger.valueOf(lo));
        return bounded.intValue();
    }

    /**
     * Python {@code int(str)}: surrounding whitespace, an optional sign, decimal digits with single
     * underscores between them.
     */
    private static Optional<BigInteger> pyInt(String raw) {
        String text = raw.strip();
        if (!PY_INT_RE.matcher(text).matches()) {
            return Optional.empty();
        }
        return Optional.of(new BigInteger(text.replace("_", "")));
    }

    /** Starlette {@code request.query_params.get(name)}: last value wins; null when absent. */
    private static String queryParam(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null || values.length == 0) {
            return null;
        }
        return values[values.length - 1];
    }

    private static String requiredParam(HttpServletRequest request, String name) {
        String raw = queryParam(request, name);
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty()) {
            throw new VisualizationBadRequest(name + " is required");
        }
        return value;
    }

    /** Python {@code round(x, ndigits)} (exact binary value, half-even). */
    private static double pyRound(double value, int ndigits) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return value;
        }
        return new BigDecimal(value).setScale(ndigits, RoundingMode.HALF_EVEN).doubleValue();
    }

    private static String truncate(String text, int maxCodePoints) {
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints));
    }

    private static boolean nonEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    private double now() {
        return clock.millis() / 1000.0;
    }

    // ---------------------------------------------------------------- Python json.dumps

    /** Python {@code json.dumps(value, ensure_ascii=False)} with the default separators. */
    static String pyJsonDumps(Object value) {
        StringBuilder sb = new StringBuilder();
        appendJson(sb, value);
        return sb.toString();
    }

    private static void appendJson(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String text) {
            appendJsonString(sb, text);
        } else if (value instanceof Boolean flag) {
            sb.append(flag ? "true" : "false");
        } else if (value instanceof Double || value instanceof Float) {
            sb.append(pyFloatRepr(((Number) value).doubleValue()));
        } else if (value instanceof BigDecimal decimal) {
            sb.append(pyFloatRepr(decimal.doubleValue()));
        } else if (value instanceof Number number) {
            sb.append(number.toString());
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                appendJsonString(sb, String.valueOf(entry.getKey()));
                sb.append(": ");
                appendJson(sb, entry.getValue());
            }
            sb.append('}');
        } else if (value instanceof Collection<?> items) {
            sb.append('[');
            boolean first = true;
            for (Object item : items) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                appendJson(sb, item);
            }
            sb.append(']');
        } else {
            appendJsonString(sb, String.valueOf(value));
        }
    }

    private static void appendJsonString(StringBuilder sb, String text) {
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /** Python {@code float.__repr__} as emitted by {@code json.dumps} (NaN/Infinity allowed). */
    private static String pyFloatRepr(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "Infinity" : "-Infinity";
        }
        if (value == 0.0) {
            return (1.0 / value) < 0 ? "-0.0" : "0.0";
        }
        String sign = value < 0 ? "-" : "";
        BigDecimal decimal = new BigDecimal(Double.toString(Math.abs(value))).stripTrailingZeros();
        String digits = decimal.unscaledValue().toString();
        int exponent = digits.length() - decimal.scale() - 1;
        if (exponent < -4 || exponent >= 16) {
            StringBuilder sb = new StringBuilder(sign).append(digits.charAt(0));
            if (digits.length() > 1) {
                sb.append('.').append(digits, 1, digits.length());
            }
            sb.append('e').append(exponent < 0 ? '-' : '+');
            int abs = Math.abs(exponent);
            if (abs < 10) {
                sb.append('0');
            }
            return sb.append(abs).toString();
        }
        String plain = decimal.toPlainString();
        if (plain.indexOf('.') < 0) {
            plain = plain + ".0";
        }
        return sign + plain;
    }

    // ---------------------------------------------------------------- infrastructure

    /** Python {@code getattr(request.app.state, "sysctx", None)}: null until the system context is running. */
    private OrchestratorSystemContext sysctxOr503() {
        OrchestratorSystemContext sysctx = sysctxProvider.getIfAvailable();
        if (sysctx == null || !sysctx.isRunning()) {
            return null;
        }
        return sysctx;
    }

    /** Body of one endpoint: returns the payload or throws one of the visualization signals. */
    @FunctionalInterface
    private interface EndpointBody {
        Map<String, Object> apply(HttpServletRequest request, OrchestratorSystemContext sysctx);
    }

    /**
     * Uniform error surface: any exception becomes a 503 JSON plus a server-side stack trace (never a bare 500).
     */
    private ResponseEntity<Object> visualizationEndpoint(HttpServletRequest request, EndpointBody body) {
        OrchestratorSystemContext sysctx = sysctxOr503();
        if (sysctx == null) {
            return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "sysctx not ready");
        }
        try {
            Map<String, Object> content = body.apply(request, sysctx);
            setDefault(content, "ok", Boolean.TRUE);
            setDefault(content, "instance_id", sysctx.instanceId());
            setDefault(content, "generated_at", pyRound(now(), 3));
            return ResponseEntity.ok(content);
        } catch (VisualizationNotFound exc) {
            return errorResponse(HttpStatus.NOT_FOUND, exc.getMessage());
        } catch (VisualizationBadRequest exc) {
            return errorResponse(HttpStatus.BAD_REQUEST, exc.getMessage());
        } catch (RuntimeException exc) {
            // Top-level endpoint boundary (Python `except Exception`): every failure becomes a 503 JSON.
            LOG.error("visualization endpoint failed: path={}", request.getRequestURI(), exc);
            String message = exc.getMessage() == null ? "" : exc.getMessage();
            return errorResponse(HttpStatus.SERVICE_UNAVAILABLE,
                truncate(exc.getClass().getSimpleName() + ": " + message, DETAIL_MAX));
        }
    }

    private static void setDefault(Map<String, Object> content, String key, Object value) {
        if (!content.containsKey(key)) {
            content.put(key, value);
        }
    }

    private static ResponseEntity<Object> errorResponse(HttpStatus status, String detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", Boolean.FALSE);
        body.put("detail", detail);
        return ResponseEntity.status(status).body(body);
    }

    // ---------------------------------------------------------------- routes

    /**
     * {@code GET /visualization/overview} - diagnostics: instance overview.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/overview")
    public ResponseEntity<Object> overview(HttpServletRequest request) {
        return visualizationEndpoint(request, this::overviewBody);
    }

    /**
     * {@code GET /visualization/session?session_id=} - diagnostics: one session state.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/session")
    public ResponseEntity<Object> session(HttpServletRequest request) {
        return visualizationEndpoint(request, this::sessionBody);
    }

    /**
     * {@code GET /visualization/scope?scope_id=&limit=} - diagnostics: one scope pool state.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/scope")
    public ResponseEntity<Object> scope(HttpServletRequest request) {
        return visualizationEndpoint(request, this::scopeBody);
    }

    /**
     * {@code GET /visualization/scopes?limit=} - diagnostics: all scopes summary.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/scopes")
    public ResponseEntity<Object> scopes(HttpServletRequest request) {
        return visualizationEndpoint(request, this::scopesBody);
    }

    /**
     * {@code GET /visualization/config} - diagnostics: db config + redis caches.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/config")
    public ResponseEntity<Object> config(HttpServletRequest request) {
        return visualizationEndpoint(request, this::configBody);
    }

    /**
     * {@code GET /visualization/stats} - diagnostics: request metrics.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/stats")
    public ResponseEntity<Object> stats(HttpServletRequest request) {
        return visualizationEndpoint(request, this::statsBody);
    }

    /**
     * {@code GET /visualization/recent_errors?limit=} - diagnostics: recent errors.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/recent_errors")
    public ResponseEntity<Object> recentErrors(HttpServletRequest request) {
        return visualizationEndpoint(request, this::recentErrorsBody);
    }

    /**
     * {@code GET /visualization/history?scope_id=&window_sec=&limit=} - diagnostics: per-scope trend samples.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/history")
    public ResponseEntity<Object> history(HttpServletRequest request) {
        return visualizationEndpoint(request, this::historyBody);
    }

    /**
     * {@code GET /visualization/evaluation?limit=} - diagnostics: system evaluation report.
     *
     * @param request the HTTP request
     * @return the payload or an error body
     */
    @GetMapping("/visualization/evaluation")
    public ResponseEntity<Object> evaluation(HttpServletRequest request) {
        return visualizationEndpoint(request, this::evaluationBody);
    }

    // ---------------------------------------------------------------- endpoint implementations

    /** Instance overview: version / redacted config summary + dependency readiness + background jobs and leader. */
    private Map<String, Object> overviewBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        AgentRuntimeConfig arc = sysctx.arc();
        ServiceConfig settings = sysctx.settings();
        Object readiness;
        try {
            readiness = sysctx.readiness();
        } catch (RuntimeException exc) {
            // Python `except Exception`: a failing readiness() is shown, not propagated.
            LOG.debug("visualization overview: readiness() raised", exc);
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("error", "readiness() raised");
            readiness = failed;
        }
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("mode", arc.mode());
        config.put("default_namespace", arc.defaultNamespace());
        config.put("sweep_interval", arc.sweepInterval());
        config.put("autoscale_interval", arc.autoscaleInterval());
        config.put("reclaim_interval", arc.reclaimInterval());
        config.put("watch_interval", arc.watchInterval());
        config.put("reconcile_interval", arc.reconcileInterval());
        config.put("health_probe_timeout", arc.healthProbeTimeout());
        config.put("default_session_ttl", arc.defaultSessionTtl());
        config.put("eval_sample_interval", arc.evalSampleInterval());
        config.put("eval_interval", arc.evalInterval());
        config.put("eval_llm_enabled", nonEmpty(arc.evalLlmBaseUrl()) && nonEmpty(arc.evalLlmModel()));
        config.put("eval_pod_budget", arc.evalPodBudget());
        config.put("kubeconfig", arc.kubeconfig());
        config.put("service_host", settings != null ? settings.host() : null);
        config.put("service_port", settings != null ? settings.port() : null);
        config.put("redis_url", settings != null ? settings.redisUrl() : null);
        config.put("db_type", settings != null ? settings.dbType() : null);
        config.put("db_host", settings != null ? settings.dbHost() : null);
        config.put("db_name", settings != null ? settings.dbName() : null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", arc.mode());
        out.put("uptime_sec", pyRound(now() - metrics.startedAt(), 1));
        out.put("pid", ProcessHandle.current().pid());
        out.put("python", System.getProperty("java.version"));
        out.put("platform", System.getProperty("os.name") + "-" + System.getProperty("os.version") + "-"
            + System.getProperty("os.arch"));
        out.put("config", redact(config));
        out.put("readiness", readiness);
        out.put("jobs", sysctx.jobsSnapshot());
        return out;
    }

    /** One session: HASH / expiry / session count of its scope / bound Pod. */
    private Map<String, Object> sessionBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        String sessionId = requiredParam(request, "session_id");
        Map<String, String> data = smState.sessionHash(sessionId);
        if (data == null || data.isEmpty()) {
            throw new VisualizationNotFound("session not found: " + sessionId);
        }
        String scopeId = data.getOrDefault("scope_id", "");
        String podId = data.getOrDefault("pod_id", "");
        Double score = smState.sessionExpiryScore(sessionId).orElse(null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", sessionId);
        payload.put("session", data);
        payload.put("expiry_score", score);
        payload.put("ttl_remaining_s", score != null ? pyRound(score - now(), 1) : null);
        if (nonEmpty(scopeId)) {
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("scope_id", scopeId);
            scope.put("session_count", smState.scopeSessionCount(scopeId));
            scope.put("candidate_pods", smState.scopePodIds(scopeId));
            payload.put("scope", scope);
        }
        if (nonEmpty(scopeId) && nonEmpty(podId)) {
            Map<String, Object> pod = new LinkedHashMap<>();
            pod.put("pod_id", podId);
            pod.put("sse_url", smState.podSseUrl(scopeId, podId));
            pod.put("deploy_ver", smState.podDeployVer(scopeId, podId));
            pod.put("session_ids_on_pod", smState.podSessionIds(scopeId, podId));
            payload.put("pod", pod);
        }
        return payload;
    }

    /** One scope pool: RM pool / per-Pod details + SM capacity gate / sessions / routing definition. */
    private Map<String, Object> scopeBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        String scopeId = requiredParam(request, "scope_id");
        int limit = clampLimit(request, 50, 1, 500);
        ConfigStore configStore = sysctx.smConfigStore();

        RoutingSnapshot snapshot = configStore.routingSnapshotView();
        RoutingScopeDef scopeDef = null;
        for (RoutingScopeDef candidate : snapshot.scopes()) {
            if (candidate.scopeId().equals(scopeId)) {
                scopeDef = candidate;
                break;
            }
        }
        Map<String, Object> routing = scopeDef != null ? scopeDef.toPayload() : null;
        Template template = scopeDef != null ? snapshot.templates().get(scopeDef.templateId()) : null;
        Map<String, String> cfg = rmState.loadScopeConfig(scopeId);
        boolean hasAny = (cfg != null && !cfg.isEmpty()) || rmState.podCount(scopeId) > 0;
        int sessionCount = smState.scopeSessionCount(scopeId);
        if (!hasAny && sessionCount == 0 && routing == null) {
            throw new VisualizationNotFound("scope not found: " + scopeId);
        }

        List<String> podIds = rmState.podIds(scopeId);
        Set<String> idle = new HashSet<>(rmState.idlePods(scopeId));
        List<Map<String, Object>> pods = new ArrayList<>();
        for (String podId : podIds.subList(0, Math.min(limit, podIds.size()))) {
            Map<String, String> info = rmState.podInfo(podId);
            Map<String, Object> pod = new LinkedHashMap<>();
            pod.put("pod_id", podId);
            pod.put("idle", idle.contains(podId));
            pod.put("health_fails", rmState.healthFails(podId));
            long idleSince = rmState.idleSince(podId);
            pod.put("idle_since", idleSince != 0 ? idleSince : null);
            @SuppressWarnings("unchecked")
            Map<String, Object> redactedInfo = (Map<String, Object>) redact(info == null ? Map.of() : info);
            pod.putAll(redactedInfo);
            pods.add(pod);
        }
        // External declared list (routing mode): declared minus the registry -> adoption state
        // (adopted = in the pool / pending = probe not passed yet, StatefulSet not up or being rebuilt)
        List<Map<String, Object>> declaredRows = new ArrayList<>();
        AgentRuntimeConfig arc = sysctx.arc();
        if (arc != null && "routing".equals(arc.deployMode())) {
            Map<String, String> declaredEntries = rmState.declaredEntries(scopeId);
            Set<String> registered = new HashSet<>(podIds);
            for (String name : new TreeSet<>(declaredEntries.keySet())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("pod", name);
                row.put("state", registered.contains(name) ? "adopted" : "pending");
                declaredRows.add(row);
            }
        }
        // Effective classification (same rules as the collector; the single-scope view does not scan the table).
        // Lifecycle = existence + expires_at (enabled was removed, 2026-09-drop-enabled-fields).
        String phase;
        if (scopeDef == null) {
            phase = "orphan_rm";
        } else if (!scopeDef.isActive() || template == null) {
            phase = "disabled";
        } else if (cfg == null || cfg.isEmpty()) {
            phase = "missing_rm_cfg";
        } else {
            phase = "active";
        }
        // SM capacity gate (template policy fields + derived values; same formula as orchestrator.py).
        // Since the 2026-09 scenario F fast-fail there is no wait queue: max_waiters / waiter_utilization are
        // gone, and the total route budget = ready_timeout + ROUTE_BUDGET_MARGIN_SEC (10).
        Map<String, Object> capacity = null;
        if (template != null) {
            int scopeConcurrency = template.scopeConcurrency();
            capacity = new LinkedHashMap<>();
            capacity.put("template_id", scopeDef.templateId());
            capacity.put("expires_at", routing != null ? routing.get("expires_at") : null);
            capacity.put("scope_concurrency", scopeConcurrency);
            capacity.put("pod_concurrency", template.podConcurrency());
            capacity.put("session_ttl", template.sessionTtl());
            capacity.put("pod_ttl", template.podTtl());
            capacity.put("min_idle_pods", template.minIdlePods());
            capacity.put("max_pods", template.maxPods()); // ceil(sc/pc), derived by Template
            capacity.put("session_utilization",
                scopeConcurrency != 0 ? pyRound((double) sessionCount / scopeConcurrency, 3) : null);
            capacity.put("route_budget_sec",
                pyRound((double) template.readyTimeout() + ROUTE_BUDGET_MARGIN_SEC, 1));
        }

        Map<String, Object> rm = new LinkedHashMap<>();
        rm.put("pod_count", rmState.podCount(scopeId));
        rm.put("idle_count", idle.size());
        rm.put("deploying_count", rmState.deployingCount(scopeId));
        rm.put("deploy_followers", rmState.deployFollowerCount(scopeId));
        rm.put("scope_config", redact(cfg));
        rm.put("pods", pods);
        rm.put("declared", declaredRows);
        rm.put("declared_count", declaredRows.size());
        rm.put("total_pods", podIds.size());
        rm.put("truncated", podIds.size() > limit);

        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("session_count", sessionCount);
        sm.put("candidate_pods", smState.scopePodIds(scopeId));
        sm.put("capacity", capacity); // effective capacity gate (null = orphan not in the snapshot)
        sm.put("routing", routing); // snapshot definition (index/template/rules); null when not in the snapshot

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope_id", scopeId);
        out.put("phase", phase);
        out.put("deploy_mode", arc != null ? arc.deployMode() : "full");
        out.put("rm", rm);
        out.put("sm", sm);
        return out;
    }

    /**
     * All scopes (RM keys union routing snapshot) with one capacity summary row per scope.
     *
     * <p>Since 2026-09 the summary also carries the SM capacity fields (scope_concurrency / session_count /
     * phase / template ownership) - after the scope refactor these were only visible in the template list and
     * the capacity derivation chain (max_pods = ceil(sc/pc)) was broken at the scope level; this endpoint closes
     * the gap. Each row costs about 5 reads per scope; lower {@code limit} in large deployments.
     */
    private Map<String, Object> scopesBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        int limit = clampLimit(request, 100, 1, 500);
        List<Map<String, Object>> rows = evalCollector.scopeInventory();
        List<Map<String, Object>> scopes = new ArrayList<>();
        for (Map<String, Object> row : rows.subList(0, Math.min(limit, rows.size()))) {
            RoutingScopeDef routing = (RoutingScopeDef) row.get("routing");
            Template template = (Template) row.get("template");
            Map<?, ?> rmConfig = row.get("rm_config") instanceof Map<?, ?> m ? m : Map.of();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("scope_id", row.get("scope_id"));
            entry.put("phase", row.get("phase"));
            entry.put("template_id", routing != null ? routing.templateId() : null);
            entry.put("expires_at",
                routing != null && routing.expiresAt() != null ? routing.toPayload().get("expires_at") : null);
            entry.put("pods", row.get("pods"));
            entry.put("idle", row.get("idle"));
            entry.put("deploying", row.get("deploying"));
            entry.put("session_count", row.get("session_count"));
            entry.put("max_pods", template != null ? template.maxPods() : rmConfig.get("max_pods"));
            entry.put("min_idle_pods", template != null ? template.minIdlePods() : rmConfig.get("min_idle_pods"));
            entry.put("scope_concurrency", template != null ? template.scopeConcurrency() : null);
            entry.put("pod_concurrency", template != null ? template.podConcurrency() : null);
            entry.put("session_ttl", template != null ? template.sessionTtl() : null);
            scopes.add(entry);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scopes", scopes);
        out.put("total", rows.size());
        out.put("truncated", rows.size() > limit);
        return out;
    }

    /** DB configuration (routing scopes + templates, redacted) + routing snapshot observation. */
    private Map<String, Object> configBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        ConfigStore configStore = sysctx.smConfigStore();

        String raw = smState.routingSnapshotRaw();
        boolean snapshotExists = raw != null && !raw.isEmpty();
        RoutingSnapshot snapshot = configStore.routingSnapshotView();

        List<Map<String, Object>> routingScopes = new ArrayList<>();
        for (RoutingScopeDef scope : configStore.listScopes()) {
            routingScopes.add(scope.toPayload());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("routing_scopes", routingScopes);
        out.put("templates", redact(configStore.listTemplates()));
        Map<String, Object> routingSnapshot = new LinkedHashMap<>();
        routingSnapshot.put("exists", snapshotExists);
        routingSnapshot.put("ver", snapshot.ver());
        routingSnapshot.put("scope_count", snapshot.scopes().size());
        routingSnapshot.put("template_count", snapshot.templates().size());
        out.put("routing_snapshot", routingSnapshot);
        Map<String, Object> redis = new LinkedHashMap<>();
        redis.put("rm_scope_configs", rmState.knownScopeIds().size());
        redis.put("rm_registered_pods", rmState.allPodIds().size());
        out.put("redis", redis);
        return out;
    }

    /**
     * Request statistics: per endpoint (this process) + per scope (Redis, aggregated over all replicas).
     *
     * <p>The scopes section is the read-only view of the 2026-09 self-evaluation data layer: route/acquire
     * counters and scaling events are batch-flushed by every replica every 5 s into
     * {@code {agent_runtime:eval}:ct:scope:{sid}}, so any replica reads the global aggregate - unlike the
     * endpoints section (view of the instance that was hit).
     */
    private Map<String, Object> statsBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        Map<String, Object> snapshot = new LinkedHashMap<>(metrics.snapshot());
        snapshot.put("pid", ProcessHandle.current().pid());
        snapshot.put("scopes", scopeCounters(sysctx));
        return snapshot;
    }

    /** Counters of all scopes (enumeration source = RM-known union snapshot scopes; eval keys are not SCANned). */
    private Map<String, Map<String, Long>> scopeCounters(OrchestratorSystemContext sysctx) {
        RoutingSnapshot snapshot = sysctx.smConfigStore().routingSnapshotView();
        Set<String> scopeIds = new TreeSet<>(rmState.knownScopeIds());
        for (RoutingScopeDef scope : snapshot.scopes()) {
            scopeIds.add(scope.scopeId());
        }
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        for (String scopeId : scopeIds) {
            Map<String, Long> counters = evalState.readCounters(scopeId);
            if (counters != null && !counters.isEmpty()) {
                out.put(scopeId, counters);
            }
        }
        return out;
    }

    /** Recent errors ring buffer (newest first; view of this process). */
    private Map<String, Object> recentErrorsBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        int limit = clampLimit(request, 50, 1, 200);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("errors", metrics.recentErrors(limit));
        return out;
    }

    /**
     * History trend samples of one scope (sys_sample every 30 s; window 1 h by default, newest first).
     *
     * <p>The data lives in Redis (25 h TTL) - it survives restarts and is globally consistent; the points use
     * compact short keys (t/p/i/d/s/w/rt/ef/eq/en/ad/ar/rc/dd, semantics in evaluation/state.py).
     */
    private Map<String, Object> historyBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        String scopeId = requiredParam(request, "scope_id");
        String rawWindow = queryParam(request, "window_sec");
        int windowSec = pyInt(rawWindow == null ? "3600" : rawWindow)
            .map(v -> clamp(v, 60, 86400))
            .orElse(3600);
        int limit = clampLimit(request, 240, 1, 1440);
        double since = now() - windowSec;
        List<Map<String, Object>> points = new ArrayList<>(evalState.samples(scopeId, since, limit));
        Collections.reverse(points); // newest first
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope_id", scopeId);
        out.put("window_sec", windowSec);
        out.put("points", points);
        out.put("counters_current", evalState.readCounters(scopeId));
        return out;
    }

    /**
     * System evaluation report (produced periodically by the sys_eval job; <b>global view</b>, read from Redis).
     *
     * <p>{@code latest} is the full report (findings/trend/caveats); {@code history} holds slimmed entries
     * (findings dropped, summary kept). Without a report (evaluation interval not reached / never ran) the
     * answer is {@code latest=null} - the normal state is not a 404. The LLM section only holds
     * status/model/latency, never credentials.
     */
    private Map<String, Object> evaluationBody(HttpServletRequest request, OrchestratorSystemContext sysctx) {
        int limit = clampLimit(request, 10, 1, 50);
        Optional<Map<String, Object>> latest = evalState.latestReport();
        List<Map<String, Object>> history = evalState.listReports(limit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("latest", latest.filter(m -> !m.isEmpty()).map(VisualizationApi::redact).orElse(null));
        out.put("history", redact(history));
        return out;
    }
}
