/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Port of agent_runtime/evaluation/llm.py (module-level constants and pure functions).
 *
 * <p>LLM analysis layer (pluggable protocol, OpenAI-compatible chat completions by default; disabled
 * automatically when the env vars are not configured).
 *
 * <p>Positioning: <b>the LLM does not analyse raw data</b>. The deterministic rule engine already
 * produced structured findings; the LLM receives a whitelisted JSON of "rule output + trend aggregates +
 * config snapshot" and only writes a narrative summary, adds risks and labels confidence. The output must
 * be strict JSON (parsed defensively; on failure the report degrades to rules only). Every additional
 * suggestion passes the policy-field whitelist so it can never reach class A fields (the deploy subset).
 *
 * <p>Security: the prompt payload is whitelisted at construction time (never contains agent_env,
 * kubeconfig, pod_spec, api_key or base_url); the call stays inside the service's own network boundary,
 * one short-lived connection every 5 minutes.
 *
 * <p>Protocol seam ({@code AGENT_RUNTIME_EVAL_LLM_PROVIDER}, default openai): every protocol difference is
 * isolated in one {@code call<Provider>} method of {@link LLMClient} returning the normalised triple
 * {@code (text, reasoning, finish)}; {@code finish} uses OpenAI semantics ("length" = truncated) and other
 * protocols map onto it. Timeout, budget self-diagnosis, degradation and {@link LLMResult} in
 * {@code analyze()} are protocol-agnostic. <b>Recipe for a new protocol</b> (add an adapter only once a
 * real endpoint exists; do not write speculative code that cannot be verified), using anthropic
 * /v1/messages as the example: path {@code {base}/v1/messages}; auth via the {@code x-api-key} header
 * (plus the {@code anthropic-version} header); system is a top-level parameter rather than a message role;
 * the response content is a list of blocks (concatenate the text blocks, count thinking blocks as
 * reasoning); map {@code stop_reason=="max_tokens"} to "length".
 *
 * <p>This class also hosts small Python-semantics helpers ({@code str()}, {@code repr()}, truthiness,
 * code-point slicing) used to keep the parsed LLM output byte-identical to the Python service.
 *
 * @since 2026-12-18
 */
public final class Llm {

    /** Prompt size guard: above this size the trend sections are truncated (keep the latest + counts). */
    public static final int PAYLOAD_MAX_BYTES = 48 * 1024;

    /** Policy fields LLM suggestions may reference (same source as rules.POLICY_FIELD_WHITELIST). */
    static final Set<String> ALLOWED_FIELDS = Set.of(
            "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl",
            "min_idle_pods");

    static final Set<String> ALLOWED_SEVERITIES = Set.of("info", "warn", "critical");

    /**
     * System prompt sent verbatim to the LLM (kept in Chinese for parity with the Python service). It
     * tells the model it is a capacity-config reviewer for the agent-runtime session orchestration
     * service, that it must only use the JSON in the user message, summarise health and risks, judge
     * the rule suggestions, optionally add suggestions restricted to the whitelisted fields, flag low
     * confidence, and answer in strict JSON with the given schema.
     */
    static final String SYSTEM_PROMPT =
            "你是 agent-runtime 会话编排服务的容量配置评审员。你只依据用户消息中"
            + "给出的 JSON 数据分析,不得编造数据。规则引擎已产出 findings;你的任务:"
            + "1) 用一段话总结系统整体健康与主要风险;2) 评估规则建议的合理性与优先级;"
            + "3) 可补充规则未覆盖的建议,但只允许引用这些配置字段: "
            + String.join(", ", new TreeSet<>(ALLOWED_FIELDS))
            + ";4) 不确定的判断标注低置信度。输出严格 JSON(无围栏无多余文本),"
            + "schema: {\"summary\": str, \"risk_notes\": [str], "
            + "\"additional_findings\": [{\"id\": str, \"severity\": "
            + "\"info|warn|critical\", \"target\": {\"scope_id\": str, "
            + "\"template_id\": str}, \"field\": str, \"current\": str, "
            + "\"suggested\": str, \"rationale\": str}], \"confidence\": "
            + "\"low|medium|high\"}";

    /**
     * Python {@code re.compile(r"^```[a-zA-Z]*\s*|\s*```$", re.MULTILINE)}. UNIX_LINES makes {@code $}
     * match only before {@code \n} (as in Python) and UNICODE_CHARACTER_CLASS makes {@code \s} Unicode-aware.
     */
    private static final Pattern FENCE_RE = Pattern.compile(
            "^```[a-zA-Z]*\\s*|\\s*```$",
            Pattern.MULTILINE | Pattern.UNIX_LINES | Pattern.UNICODE_CHARACTER_CLASS);

    /** Python {@code json.loads}: rejects trailing content, accepts NaN/Infinity. */
    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .build();

    private static final List<String> SERVICE_KEYS = List.of(
            "eval_interval", "eval_sample_interval",
            "pod_budget");

    private static final List<String> SCOPE_KEYS = List.of(
            "scope_id", "phase", "scope_concurrency", "pod_concurrency",
            "session_ttl", "pod_ttl", "min_idle_pods", "max_pods",
            "pods", "idle", "session_count", "trend");

    private Llm() {
    }

    // ----------------------------------------------------------------------
    // Prompt construction and parsing (pure functions, unit-tested)

    /**
     * Whitelist projection plus size guard (truncates the per-scope trend sections when too large).
     *
     * <p>The payload is assembled by the evaluator: {@code {service, scopes, findings}}; here it is only
     * narrowed defensively: keys are whitelisted level by level and the trend is cut when the serialised
     * form exceeds the limit.
     *
     * @param payload evaluator payload
     * @return the projected prompt payload
     */
    public static Map<String, Object> buildPrompt(Map<String, Object> payload) {
        Map<String, Object> out = filterService(payload.get("service"));
        List<Map<String, Object>> scopes = new ArrayList<>();
        Object rawScopes = payload.containsKey("scopes") ? payload.get("scopes") : List.of();
        for (Object scope : iterate(rawScopes)) {
            scopes.add(filterScope(scope));
        }
        Object findings = payload.containsKey("findings") ? payload.get("findings") : List.of();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", out);
        result.put("scopes", scopes);
        result.put("findings", findings);
        String text = dumps(result);
        if (text.getBytes(StandardCharsets.UTF_8).length <= PAYLOAD_MAX_BYTES) {
            return result;
        }
        // Truncate: keep only the latest trend point of each scope
        for (Map<String, Object> scope : scopes) {
            Object trend = scope.get("trend");
            if (trend instanceof List<?> list && !list.isEmpty()) {
                scope.put("trend", new ArrayList<>(list.subList(list.size() - 1, list.size())));
            }
        }
        result.put("_truncated", Boolean.TRUE);
        return result;
    }

    private static Map<String, Object> filterService(Object service) {
        Map<?, ?> src = service instanceof Map<?, ?> map ? map : Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : SERVICE_KEYS) {
            if (src.containsKey(key)) {
                out.put(key, src.get(key));
            }
        }
        return out;
    }

    private static Map<String, Object> filterScope(Object scope) {
        Map<?, ?> src = scope instanceof Map<?, ?> map ? map : Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : SCOPE_KEYS) {
            if (src.containsKey(key)) {
                out.put(key, src.get(key));
            }
        }
        return out;
    }

    /**
     * Parses the LLM output into a controlled structure; anything non-conforming raises
     * {@link IllegalArgumentException} (Python {@code ValueError}; the caller degrades).
     *
     * <p>Strip the ```json fence, {@code json.loads}, validate the structure, then filter every
     * additional_findings item through the whitelist (only policy fields; violating items are dropped
     * entirely, never guessed or rewritten).
     *
     * @param text raw LLM output
     * @return the controlled analysis structure
     * @throws IllegalArgumentException when the output is not a parseable JSON object
     */
    public static Map<String, Object> parseLlmAnalysis(String text) {
        String stripped = pyStrip(FENCE_RE.matcher(pyStrip(text == null ? "" : text)).replaceAll(""));
        if (!stripped.startsWith("{")) {
            throw new IllegalArgumentException("llm output is not a JSON object");
        }
        Object data;
        try {
            data = JSON.readValue(stripped, Object.class);
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("llm output not parseable: " + exc.getOriginalMessage(), exc);
        }
        if (!(data instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("llm output is not a JSON object");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", slice(pyStr(or(map.get("summary"), "")), 1000));
        List<String> riskNotes = new ArrayList<>();
        for (Object note : iterate(or(map.get("risk_notes"), List.of()))) {
            if (note instanceof String str) {
                riskNotes.add(slice(str, 300));
            }
        }
        out.put("risk_notes", riskNotes.size() > 10 ? new ArrayList<>(riskNotes.subList(0, 10)) : riskNotes);
        Object confidence = map.get("confidence");
        String confidenceStr = pyStr(confidence);
        out.put("confidence",
                "low".equals(confidenceStr) || "medium".equals(confidenceStr) || "high".equals(confidenceStr)
                        ? confidenceStr : "low");
        List<Map<String, Object>> additional = new ArrayList<>();
        out.put("additional_findings", additional);
        Object rawFindings = map.get("additional_findings");
        if (rawFindings instanceof List<?> list) {
            for (Object element : list) {
                if (!(element instanceof Map<?, ?> item)) {
                    continue;
                }
                String field = pyStr(or(item.get("field"), ""));
                if (!ALLOWED_FIELDS.contains(field)) {
                    continue;        // Out-of-bounds suggestion (class A / unknown field): drop the whole item
                }
                String severity = pyStr(or(item.get("severity"), "info"));
                Map<String, Object> finding = new LinkedHashMap<>();
                finding.put("id", slice(pyStr(or(item.get("id"), "LLM-ADVICE")), 80));
                finding.put("severity", ALLOWED_SEVERITIES.contains(severity) ? severity : "info");
                Map<String, Object> target = new LinkedHashMap<>();
                target.put("scope_id", pyStr(or(pyGet(or(item.get("target"), Map.of()), "scope_id"), "")));
                target.put("template_id", pyStr(or(pyGet(or(item.get("target"), Map.of()), "template_id"), "")));
                finding.put("target", target);
                finding.put("field", field);
                finding.put("current", slice(pyStr(or(item.get("current"), "")), 200));
                finding.put("suggested", slice(pyStr(or(item.get("suggested"), "")), 200));
                finding.put("rationale", slice(pyStr(or(item.get("rationale"), "")), 500));
                additional.add(finding);
            }
        }
        return out;
    }

    // ----------------------------------------------------------------------
    // Python-semantics helpers (Java-only)

    /**
     * Python {@code json.dumps(value, ensure_ascii=False, separators=(",", ":"))}.
     *
     * @param value JSON-compatible value
     * @return compact JSON text
     */
    static String dumps(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException exc) {
            throw new UncheckedIOException(exc);
        }
    }

    /**
     * Python truthiness of a JSON-like value.
     *
     * @param value value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof CharSequence seq) {
            return seq.length() > 0;
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.signum() != 0;
        }
        if (value instanceof Double || value instanceof Float) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof BigInteger big) {
            return big.signum() != 0;
        }
        if (value instanceof Number number) {
            return number.longValue() != 0L;
        }
        return true;
    }

    /**
     * Python {@code value or fallback}.
     *
     * @param value value
     * @param fallback fallback when value is falsy
     * @return value when truthy, otherwise fallback
     */
    static Object or(Object value, Object fallback) {
        return truthy(value) ? value : fallback;
    }

    /**
     * Python {@code obj.get(key)} on a value that must be a dict; any other type raises like Python's
     * {@code AttributeError} (not a {@code ValueError}, so it is not treated as a parse failure).
     */
    private static Object pyGet(Object obj, String key) {
        if (obj instanceof Map<?, ?> map) {
            return map.get(key);
        }
        throw new IllegalStateException("AttributeError: '" + pyTypeName(obj) + "' object has no attribute 'get'");
    }

    /**
     * Python iteration over a JSON value: lists yield elements, strings yield characters, dicts yield
     * keys; anything else raises like Python's {@code TypeError}.
     */
    private static Iterable<?> iterate(Object value) {
        if (value instanceof Iterable<?> iterable) {
            return iterable;
        }
        if (value instanceof Map<?, ?> map) {
            return map.keySet();
        }
        if (value instanceof String str) {
            return () -> new Iterator<Object>() {
                private int index;

                @Override
                public boolean hasNext() {
                    return index < str.length();
                }

                @Override
                public Object next() {
                    int cp = str.codePointAt(index);
                    index += Character.charCount(cp);
                    return new String(Character.toChars(cp));
                }
            };
        }
        throw new IllegalStateException("TypeError: '" + pyTypeName(value) + "' object is not iterable");
    }

    private static String pyTypeName(Object value) {
        if (value == null) {
            return "NoneType";
        }
        if (value instanceof Boolean) {
            return "bool";
        }
        if (value instanceof String) {
            return "str";
        }
        if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
            return "float";
        }
        if (value instanceof Number) {
            return "int";
        }
        if (value instanceof List<?>) {
            return "list";
        }
        if (value instanceof Map<?, ?>) {
            return "dict";
        }
        return value.getClass().getSimpleName();
    }

    /**
     * Python {@code text[:n]} (slices by code points, not UTF-16 units).
     *
     * @param text text
     * @param n maximum number of code points
     * @return the prefix
     */
    static String slice(String text, int n) {
        if (text.codePointCount(0, text.length()) <= n) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, n));
    }

    /**
     * Python {@code str.strip()} (Unicode whitespace).
     *
     * @param text text
     * @return stripped text
     */
    static String pyStrip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isPySpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u001c' || c == '\u001d'
                || c == '\u001e' || c == '\u001f' || c == '\u0085';
    }

    /**
     * Python {@code str(value)} for JSON-like values.
     *
     * @param value value
     * @return Python string form
     */
    static String pyStr(Object value) {
        if (value instanceof String str) {
            return str;
        }
        return pyRepr(value);
    }

    /**
     * Python {@code repr(value)} for JSON-like values.
     *
     * @param value value
     * @return Python repr form
     */
    static String pyRepr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean bool) {
            return bool ? "True" : "False";
        }
        if (value instanceof String str) {
            return reprString(str);
        }
        if (value instanceof Double || value instanceof Float) {
            return reprFloat(((Number) value).doubleValue());
        }
        if (value instanceof BigDecimal decimal) {
            return reprFloat(decimal.doubleValue());
        }
        if (value instanceof Number number) {
            return number.toString();
        }
        if (value instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(pyRepr(entry.getKey())).append(": ").append(pyRepr(entry.getValue()));
            }
            return sb.append('}').toString();
        }
        if (value instanceof Collection<?> collection) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object element : collection) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(pyRepr(element));
            }
            return sb.append(']').toString();
        }
        return value.toString();
    }

    private static String reprFloat(double d) {
        if (Double.isNaN(d)) {
            return "nan";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "inf" : "-inf";
        }
        if (d == 0.0) {
            return (1.0 / d) < 0 ? "-0.0" : "0.0";
        }
        BigDecimal bd = new BigDecimal(Double.toString(d)).stripTrailingZeros();
        int exponent = bd.precision() - bd.scale() - 1;
        if (exponent >= -4 && exponent < 16) {
            String plain = bd.toPlainString();
            return plain.contains(".") ? plain : plain + ".0";
        }
        String digits = bd.unscaledValue().abs().toString();
        StringBuilder sb = new StringBuilder();
        if (bd.signum() < 0) {
            sb.append('-');
        }
        sb.append(digits.charAt(0));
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

    private static String reprString(String str) {
        char quote = str.indexOf('\'') >= 0 && str.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder sb = new StringBuilder().append(quote);
        int i = 0;
        while (i < str.length()) {
            int cp = str.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == quote || cp == '\\') {
                sb.append('\\').appendCodePoint(cp);
            } else if (cp == '\t') {
                sb.append("\\t");
            } else if (cp == '\n') {
                sb.append("\\n");
            } else if (cp == '\r') {
                sb.append("\\r");
            } else if (cp < ' ' || cp == 0x7f) {
                sb.append(String.format(Locale.ROOT, "\\x%02x", cp));
            } else if (cp < 0x7f) {
                sb.appendCodePoint(cp);
            } else if (isPrintable(cp)) {
                sb.appendCodePoint(cp);
            } else if (cp <= 0xff) {
                sb.append(String.format(Locale.ROOT, "\\x%02x", cp));
            } else if (cp <= 0xffff) {
                sb.append(String.format(Locale.ROOT, "\\u%04x", cp));
            } else {
                sb.append(String.format(Locale.ROOT, "\\U%08x", cp));
            }
        }
        return sb.append(quote).toString();
    }

    private static boolean isPrintable(int cp) {
        if (cp == ' ') {
            return true;
        }
        int type = Character.getType(cp);
        return !(Character.isISOControl(cp)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SPACE_SEPARATOR
                || type == Character.UNASSIGNED
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE);
    }
}
