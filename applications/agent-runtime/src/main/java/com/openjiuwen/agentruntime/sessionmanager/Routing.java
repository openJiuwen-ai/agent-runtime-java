/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.runtime.foundation.configcontract.Containers;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>Pure routing-match layer (scope refactor): routing_rules expression parsing / scope definition plus
 * snapshot (de)serialisation.
 *
 * <p>Match semantics (authoritative definition: {@code .agents/agent-docs/specs/agent_runtime/session-manager.md}
 * of the Python repository):
 * <ul>
 *   <li>routing_rules is a boolean expression <b>string</b>; conditions are combined freely with and/or and
 *   parentheses: {@code group_id not in ('g1', 'g2') and (user_id in ('admin') or bot_id in ('b1'))};
 *   precedence: condition &gt; and &gt; or (same as SQL/Python), parentheses group explicitly; the keywords
 *   and/or/in/not are case-insensitive; field names are a fixed lower-case enumeration;</li>
 *   <li>condition = field (user_id|bot_id|group_id) op (in|not in) ('v1', 'v2', ...); {@code in} means the
 *   value is in values; {@code not_in} means it is not; empty values (): in is always false, not_in always
 *   true;</li>
 *   <li>a scope hits when routing_rules is empty (null / empty / whitespace only: wildcard fallback) or the
 *   expression is true;</li>
 *   <li>traversal: scopes sorted by (index ASC, scope_id ASC), first-fit, stop at the first hit;</li>
 *   <li>a scope that references a missing template is treated as a miss and falls through to the next one
 *   (defensive, should not happen normally);</li>
 *   <li>a scope whose own {@code expires_at} has passed is treated as a miss and falls through (lifecycle =
 *   existence + expires_at; the boolean switch was removed, see 2026-09-drop-enabled-fields);</li>
 *   <li>no match: ConfigNotFound (503), raised by the caller.</li>
 * </ul>
 *
 * <p>Parse failures (unknown field / bare {@code not} / dangling parenthesis / unquoted value ...) are rejected
 * when config_sync validates the delivery (InvalidParams 400); snapshot deserialisation
 * ({@link #snapshotFromJson(String)}) targets the runtime's own data, corruption raises
 * {@link IllegalArgumentException} (Python {@code ValueError}). Expression limits: length 8000, parenthesis
 * nesting 32 (defensive; normal scope expressions are far smaller).
 *
 * <p>This module has zero Redis/DB dependencies (it only uses Template) and can be unit-tested alone.
 *
 * @since 2026-12-18
 */
public final class Routing {
    /** Valid condition field names (case-sensitive). */
    public static final Set<String> VALID_FIELDS = Set.of("user_id", "group_id", "bot_id");

    /**
     * scope_id is embedded in Redis key names ({@code scope:{sid}:*}) and in the {@code "{scope}:{pod}"} entries
     * of pods:registered (split at the first ':'), so ':' is forbidden; '*' (SCAN wildcard), spaces and any
     * non-ASCII character are forbidden too.
     */
    public static final Pattern SCOPE_ID_RE = Pattern.compile("^[0-9A-Za-z._-]{1,128}$");

    /** Defensive limit: normal scope expressions (dozens of conditions) are far smaller. */
    public static final int MAX_EXPR_LEN = 8000;

    /** Defensive parenthesis nesting limit. */
    public static final int MAX_EXPR_DEPTH = 32;

    /**
     * All Template fields (dataclass order is the serialisation order; int/bool values are coerced by the type
     * of the default instance).
     */
    public static final List<String> TEMPLATE_FIELDS = List.of(
            "template_id", "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods",
            "periodic_refresh_enabled", "periodic_refresh_times", "periodic_refresh_timezone", "namespace",
            "node_name", "fs_group", "pod_name", "sse_path", "pod_labels", "ready_timeout", "ready_poll_interval",
            "main_container", "sidecars", "init_sidecars", "kubeconfig", "template_name", "description", "data");

    /** Template fields whose default is an int (coerced with Python {@code int(value)}). */
    private static final Set<String> TEMPLATE_INT_FIELDS = Set.of(
            "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods", "ready_timeout",
            "ready_poll_interval");

    /** Template fields whose default is a bool (coerced with Python {@code bool(value)}). */
    private static final Set<String> TEMPLATE_BOOL_FIELDS = Set.of("periodic_refresh_enabled");

    private static final Comparator<RoutingScopeDef> SCOPE_ORDER =
            Comparator.comparingInt(RoutingScopeDef::index).thenComparing(RoutingScopeDef::scopeId);

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private Routing() {
    }

    // ------------------------------------------------------------------ expression string parsing (config_sync)

    /**
     * routing_rules expression string to expression tree; invalid input raises InvalidParams.
     *
     * <p>The non-empty check is the caller's job (an empty string is the wildcard, not a parse error).
     *
     * @param text expression string
     * @return parsed expression tree
     * @throws InvalidParams when the expression is too long or invalid
     */
    public static BoolNode parseRoutingExpr(String text) {
        int length = PyCompat.len(text);
        if (length > MAX_EXPR_LEN) {
            throw new InvalidParams("routing_rules longer than " + MAX_EXPR_LEN + " chars: " + length);
        }
        return new Parser(text).parse();
    }

    /**
     * Wire scope to RoutingScopeDef; the template reference must be inside this batch's template set.
     *
     * <p>Residual defence (2026-09-drop-enabled-fields): a payload carrying {@code enabled} with the value false
     * is treated as absent and returns empty (the caller drops it and warns), equivalent to the sender deleting
     * the scope. It is not silently ignored (that would re-open admission for stored disabled configs after an
     * upgrade). {@code enabled=true} or any other value: the key is ignored. The field itself is removed;
     * disabling means deleting from the payload.
     *
     * @param payload raw wire item (expected to be a JSON object)
     * @param knownTemplateIds template ids of the same payload
     * @return the scope definition, or empty when {@code enabled} is false
     * @throws InvalidParams on any validation failure
     */
    public static Optional<RoutingScopeDef> parseScope(Object payload, Set<String> knownTemplateIds) {
        if (!(payload instanceof Map)) {
            throw new InvalidParams("scope item must be an object, got " + PyCompat.repr(payload));
        }
        Map<?, ?> item = (Map<?, ?>) payload;
        String scopeId = PyCompat.str(PyCompat.or(item.get("scope_id"), ""));
        if (!SCOPE_ID_RE.matcher(scopeId).matches()) {
            throw new InvalidParams("invalid scope_id " + PyCompat.repr(scopeId) + ": must match "
                    + SCOPE_ID_RE.pattern() + " (no ':', '*', whitespace or unicode)");
        }
        Object indexRaw = item.get("index");
        if (indexRaw instanceof Boolean || !PyCompat.isInt(indexRaw) || !fitsInt(indexRaw)) {
            throw new InvalidParams("scope " + PyCompat.repr(scopeId) + " requires an integer index, got "
                    + PyCompat.repr(indexRaw));
        }
        int index = ((Number) indexRaw).intValue();
        String templateId = PyCompat.str(PyCompat.or(item.get("template_id"), ""));
        if (templateId.isEmpty()) {
            throw new InvalidParams("scope " + PyCompat.repr(scopeId) + " requires template_id");
        }
        if (!knownTemplateIds.contains(templateId)) {
            throw new InvalidParams("scope " + PyCompat.repr(scopeId) + " references unknown template "
                    + PyCompat.repr(templateId) + " (template must be in the same payload)");
        }
        Object exprObj = item.get("routing_rules");
        if (exprObj == null) {
            exprObj = "";
        }
        if (!(exprObj instanceof String)) {
            throw new InvalidParams("scope " + PyCompat.repr(scopeId) + " routing_rules must be a boolean "
                    + "expression string (or null/empty for the wildcard scope), e.g. "
                    + "\"user_id in ('admin') or group_id not in ('g1')\", got "
                    + pyTypeName(exprObj) + ": " + PyCompat.repr(exprObj));
        }
        String exprRaw = (String) exprObj;
        BoolNode rule;
        try {
            rule = Parser.isPyBlank(exprRaw) ? null : parseRoutingExpr(exprRaw);
        } catch (InvalidParams exc) {
            throw new InvalidParams("scope " + PyCompat.repr(scopeId) + ": " + exc.getMessage(), null, exc);
        }
        if (Boolean.FALSE.equals(item.get("enabled"))) {
            return Optional.empty();
        }
        LocalDateTime expiresAt;
        try {
            expiresAt = parseDatetime(item.get("expires_at"), "scope " + PyCompat.repr(scopeId) + ".expires_at");
        } catch (IllegalArgumentException exc) {
            throw new InvalidParams(exc.getMessage(), null, exc);
        }
        Object dataRaw = item.get("data");
        if (dataRaw != null && !(dataRaw instanceof Map)) {
            throw new InvalidParams("scope " + PyCompat.repr(scopeId) + " data must be an object or null, got "
                    + pyTypeName(dataRaw));
        }
        return Optional.of(new RoutingScopeDef(scopeId, index, templateId, exprRaw, rule, expiresAt,
                asStringKeyMap(dataRaw)));
    }

    /**
     * Whether an active empty-expression (wildcard) scope exists. The sender should guarantee one; the server
     * only warns when it is missing.
     *
     * @param scopes scopes to inspect
     * @return true when an active wildcard scope exists (evaluated at the current UTC time)
     */
    public static boolean hasWildcardScope(Iterable<RoutingScopeDef> scopes) {
        for (RoutingScopeDef scope : scopes) {
            if (scope.rule() == null && scope.isActive()) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ matching (route hot path)

    /**
     * First-fit in {@code (index, scope_id)} order at the current UTC time; expired scopes and scopes with a
     * missing (dangling) template are skipped.
     *
     * @param snapshot routing snapshot
     * @param userId user id, may be null
     * @param groupId group id, may be null
     * @param botId bot id, may be null
     * @return the first matching scope, or empty
     */
    public static Optional<RoutingScopeDef> matchScope(RoutingSnapshot snapshot, String userId, String groupId,
            String botId) {
        return matchScope(snapshot, userId, groupId, botId, null);
    }

    /**
     * First-fit in {@code (index, scope_id)} order; expired scopes and scopes with a missing (dangling) template
     * are skipped.
     *
     * @param snapshot routing snapshot
     * @param userId user id, may be null
     * @param groupId group id, may be null
     * @param botId bot id, may be null
     * @param now naive UTC reference time, or null for the current UTC time
     * @return the first matching scope, or empty
     */
    public static Optional<RoutingScopeDef> matchScope(RoutingSnapshot snapshot, String userId, String groupId,
            String botId, LocalDateTime now) {
        for (RoutingScopeDef scope : snapshot.scopes()) {
            if (!scope.isActive(now)) {
                continue;
            }
            Template template = snapshot.templates().get(scope.templateId());
            if (template == null) {
                continue;
            }
            if (scope.matches(userId, groupId, botId)) {
                return Optional.of(scope);
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------ Template <-> JSON (snapshot carrier)

    /**
     * All Template fields to a map (snapshot storage; contains kubeconfig, visible only to the internal control
     * plane).
     *
     * @param template template
     * @return ordered map keyed by the Python field names
     */
    public static Map<String, Object> templateToJson(Template template) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template_id", template.templateId());
        out.put("scope_concurrency", template.scopeConcurrency());
        out.put("pod_concurrency", template.podConcurrency());
        out.put("session_ttl", template.sessionTtl());
        out.put("pod_ttl", template.podTtl());
        out.put("min_idle_pods", template.minIdlePods());
        out.put("periodic_refresh_enabled", template.periodicRefreshEnabled());
        out.put("periodic_refresh_times", template.periodicRefreshTimes());
        out.put("periodic_refresh_timezone", template.periodicRefreshTimezone());
        out.put("namespace", template.namespace());
        out.put("node_name", template.nodeName());
        out.put("fs_group", template.fsGroup());
        out.put("pod_name", template.podName());
        out.put("sse_path", template.ssePath());
        out.put("pod_labels", template.podLabels());
        out.put("ready_timeout", template.readyTimeout());
        out.put("ready_poll_interval", template.readyPollInterval());
        out.put("main_container", template.mainContainer());
        out.put("sidecars", template.sidecars());
        out.put("init_sidecars", template.initSidecars());
        out.put("kubeconfig", template.kubeconfig());
        out.put("template_name", template.templateName());
        out.put("description", template.description());
        out.put("data", template.data());
        return out;
    }

    /**
     * Snapshot map to Template; unknown keys are ignored, int/bool fields are coerced by the type of their
     * default value.
     *
     * <p>A legacy flat snapshot (written before the unified canonical form: has {@code agent_image} and no
     * {@code main_container}) raises: it is judged corrupt and rebuilt (the lifespan ensure_snapshot already
     * rebuilds unconditionally; this is the double guard of the cold-read path).
     *
     * @param payload snapshot template object
     * @return template
     * @throws IllegalArgumentException (Python {@code ValueError}/{@code TypeError}) for legacy or broken input
     */
    public static Template templateFromJson(Map<String, Object> payload) {
        if (!payload.containsKey("main_container") && payload.containsKey("agent_image")) {
            throw new IllegalArgumentException(
                    "legacy flat-form template snapshot (pre unified-canonical); rebuild required");
        }
        Map<String, Object> kwargs = new LinkedHashMap<>();
        for (String name : TEMPLATE_FIELDS) {
            Object value = payload.get(name);
            if (value == null) {
                continue;
            }
            if (TEMPLATE_BOOL_FIELDS.contains(name)) {
                value = PyCompat.truthy(value);
            } else if (TEMPLATE_INT_FIELDS.contains(name)) {
                value = pyInt(value);
            }
            kwargs.put(name, value);
        }
        return newTemplate(kwargs);
    }

    /**
     * Python {@code Template(**kwargs)}: missing keys take the dataclass defaults; the Template constructor
     * applies its own canonical normalisation (containers, sse_path, periodic refresh, pod_labels).
     */
    @SuppressWarnings("unchecked")
    private static Template newTemplate(Map<String, Object> kwargs) {
        if (!kwargs.containsKey("template_id")) {
            throw new IllegalArgumentException(
                    "Template.__init__() missing 1 required positional argument: 'template_id'");
        }
        Object times = kwargs.get("periodic_refresh_times");
        List<String> refreshTimes = new ArrayList<>();
        if (times instanceof List) {
            for (Object entry : (List<Object>) times) {
                if (entry != null) {
                    refreshTimes.add(PyCompat.str(entry));
                }
            }
        }
        Object labels = kwargs.get("pod_labels");
        Map<String, String> podLabels = new LinkedHashMap<>();
        if (labels instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) labels).entrySet()) {
                if (entry.getKey() instanceof String && entry.getValue() instanceof String) {
                    podLabels.put((String) entry.getKey(), (String) entry.getValue());
                }
            }
        }
        Object main = kwargs.get("main_container");
        Map<String, Object> mainContainer = main instanceof Map
                ? (Map<String, Object>) main : Containers.defaultMainContainer();
        Object dataRaw = kwargs.get("data");
        Map<String, Object> data = dataRaw instanceof Map
                ? (Map<String, Object>) dataRaw : new LinkedHashMap<>();
        return new Template(
                PyCompat.str(kwargs.get("template_id")),
                intOr(kwargs, "scope_concurrency", 3),
                intOr(kwargs, "pod_concurrency", 2),
                intOr(kwargs, "session_ttl", 60),
                intOr(kwargs, "pod_ttl", 300),
                intOr(kwargs, "min_idle_pods", 0),
                Boolean.TRUE.equals(kwargs.get("periodic_refresh_enabled")),
                refreshTimes,
                strOr(kwargs, "periodic_refresh_timezone", "Asia/Shanghai"),
                strOr(kwargs, "namespace", "default"),
                strOr(kwargs, "node_name", null),
                kwargs.containsKey("fs_group") ? pyInt(kwargs.get("fs_group")) : null,
                strOr(kwargs, "pod_name", "agentserver"),
                strOr(kwargs, "sse_path", "/sse"),
                podLabels,
                intOr(kwargs, "ready_timeout", 300),
                intOr(kwargs, "ready_poll_interval", 2),
                mainContainer,
                containerList(kwargs.get("sidecars")),
                containerList(kwargs.get("init_sidecars")),
                strOr(kwargs, "kubeconfig", null),
                strOr(kwargs, "template_name", ""),
                strOr(kwargs, "description", ""),
                data);
    }

    // ------------------------------------------------------------------ snapshot (de)serialisation

    /**
     * Builds a snapshot: scopes sorted by {@code (index ASC, scope_id ASC)}.
     *
     * @param scopes scope definitions
     * @param templates templates
     * @param ver snapshot version
     * @return snapshot
     */
    public static RoutingSnapshot buildSnapshot(Iterable<RoutingScopeDef> scopes, Iterable<Template> templates,
            long ver) {
        Map<String, Template> byId = new LinkedHashMap<>();
        for (Template template : templates) {
            byId.put(template.templateId(), template);
        }
        List<RoutingScopeDef> sorted = new ArrayList<>();
        scopes.forEach(sorted::add);
        sorted.sort(SCOPE_ORDER);
        return new RoutingSnapshot(ver, byId, sorted);
    }

    /**
     * Snapshot to deterministic JSON (Python {@code json.dumps(..., ensure_ascii=False, sort_keys=True)}, byte
     * for byte; routing_rules is stored as the original string, so the same config gives the same text).
     *
     * @param snapshot snapshot
     * @return JSON text
     */
    public static String snapshotToJson(RoutingSnapshot snapshot) {
        Map<String, Object> templates = new LinkedHashMap<>();
        for (Map.Entry<String, Template> entry : snapshot.templates().entrySet()) {
            templates.put(entry.getKey(), templateToJson(entry.getValue()));
        }
        List<Object> scopes = new ArrayList<>();
        for (RoutingScopeDef scope : snapshot.scopes()) {
            scopes.add(scope.toPayload());
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("ver", snapshot.ver());
        root.put("templates", templates);
        root.put("scopes", scopes);
        StringBuilder out = new StringBuilder();
        writeJson(out, root);
        return out.toString();
    }

    /**
     * JSON to snapshot; a structurally broken text raises (the caller triggers a DB rebuild).
     *
     * @param text snapshot JSON
     * @return snapshot
     * @throws IllegalArgumentException (Python {@code ValueError}) {@code "routing snapshot corrupt: ..."}
     */
    public static RoutingSnapshot snapshotFromJson(String text) {
        long ver;
        Map<String, Template> templates = new LinkedHashMap<>();
        List<RoutingScopeDef> scopes = new ArrayList<>();
        try {
            Object parsed = JSON.readValue(text, Object.class);
            Map<String, Object> data = asObject(parsed, "snapshot");
            ver = pyInt(require(data, "ver")).longValue();
            for (Map.Entry<String, Object> entry : asObject(require(data, "templates"), "templates").entrySet()) {
                templates.put(entry.getKey(), templateFromJson(asObject(entry.getValue(), "template")));
            }
            Object scopeList = require(data, "scopes");
            if (!(scopeList instanceof List)) {
                throw new IllegalArgumentException(
                        "'" + pyTypeName(scopeList) + "' object is not iterable");
            }
            for (Object item : (List<?>) scopeList) {
                scopes.add(scopeItem(item));
            }
            scopes.sort(SCOPE_ORDER);
        } catch (JsonProcessingException | RuntimeException exc) {
            // Mirrors Python "except Exception": any structural corruption becomes ValueError.
            throw new IllegalArgumentException("routing snapshot corrupt: " + exc.getMessage(), exc);
        }
        return new RoutingSnapshot(ver, templates, scopes);
    }

    private static RoutingScopeDef scopeItem(Object raw) {
        Map<String, Object> item = asObject(raw, "scope");
        Object exprObj = item.get("routing_rules");
        if (exprObj == null) {
            exprObj = "";
        }
        if (!(exprObj instanceof String)) {
            throw new IllegalArgumentException("routing_rules must be a string, got " + pyTypeName(exprObj));
        }
        String expr = (String) exprObj;
        LocalDateTime expiresAt = parseDatetime(item.get("expires_at"), "datetime");
        Object dataRaw = item.get("data");
        if (dataRaw != null && !(dataRaw instanceof Map)) {
            throw new IllegalArgumentException("data must be an object or null, got " + pyTypeName(dataRaw));
        }
        Number index = pyInt(require(item, "index"));
        if (!fitsInt(index)) {
            throw new IllegalArgumentException("index out of range: " + index);
        }
        return new RoutingScopeDef(
                PyCompat.str(require(item, "scope_id")),
                index.intValue(),
                PyCompat.str(require(item, "template_id")),
                expr,
                Parser.isPyBlank(expr) ? null : parseRoutingExpr(expr),
                expiresAt,
                asStringKeyMap(dataRaw));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Python {@code datetime.isoformat()} of a naive datetime: {@code YYYY-MM-DDTHH:MM:SS[.ffffff]}.
     *
     * @param value naive UTC datetime
     * @return ISO text with microsecond precision when non-zero
     */
    static String isoformat(LocalDateTime value) {
        int micros = value.getNano() / 1000;
        String base = String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d", value.getYear(),
                value.getMonthValue(), value.getDayOfMonth(), value.getHour(), value.getMinute(), value.getSecond());
        return micros == 0 ? base : base + String.format(Locale.ROOT, ".%06d", micros);
    }

    /** Python {@code util.parse_datetime(value, field=...)}; ValueError maps to IllegalArgumentException. */
    private static LocalDateTime parseDatetime(Object value, String field) {
        return Util.parseDatetime(value, field).orElse(null);
    }

    /** Python {@code type(value).__name__} for the JSON object model. */
    static String pyTypeName(Object value) {
        String name;
        if (value == null) {
            name = "NoneType";
        } else if (value instanceof Boolean) {
            name = "bool";
        } else if (value instanceof String) {
            name = "str";
        } else if (PyCompat.isInt(value)) {
            name = "int";
        } else if (value instanceof Number) {
            name = "float";
        } else if (value instanceof Map) {
            name = "dict";
        } else if (value instanceof Collection) {
            name = "list";
        } else {
            name = value.getClass().getSimpleName();
        }
        return name;
    }

    /** Python {@code int(value)}; raises IllegalArgumentException where Python raises ValueError/TypeError. */
    private static Integer pyInt(Object value) {
        if (value instanceof Boolean) {
            return ((Boolean) value) ? 1 : 0;
        }
        Number number = PyCompat.pyIntConvert(value).orElseThrow(() -> new IllegalArgumentException(
                "invalid literal for int(): " + PyCompat.repr(value)));
        if (!fitsInt(number)) {
            throw new IllegalArgumentException("integer out of range: " + number);
        }
        return number.intValue();
    }

    private static boolean fitsInt(Object value) {
        if (value instanceof BigInteger) {
            return ((BigInteger) value).bitLength() < Integer.SIZE;
        }
        if (value instanceof Long) {
            long v = (Long) value;
            return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
        }
        return value instanceof Integer || value instanceof Short || value instanceof Byte;
    }

    private static int intOr(Map<String, Object> kwargs, String name, int fallback) {
        Object value = kwargs.get(name);
        return value instanceof Integer ? (Integer) value : fallback;
    }

    private static String strOr(Map<String, Object> kwargs, String name, String fallback) {
        return kwargs.containsKey(name) ? PyCompat.str(kwargs.get(name)) : fallback;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> containerList(Object value) {
        // Non-list values normalise to None inside Template (normalize_containers), so pass null for them.
        return value instanceof List ? (List<Map<String, Object>>) value : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringKeyMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value, String what) {
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException(what + " must be an object, got " + pyTypeName(value));
        }
        return (Map<String, Object>) value;
    }

    /** Python {@code payload[key]}: a missing key raises KeyError, whose text is the key repr. */
    private static Object require(Map<String, Object> payload, String key) {
        if (!payload.containsKey(key)) {
            throw new IllegalArgumentException(PyCompat.repr(key));
        }
        return payload.get(key);
    }

    // ------------------------------------------------------------------ Python json.dumps(ensure_ascii=False,
    // sort_keys=True) with the default separators (", ", ": ")

    private static void writeJson(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value) ? "true" : "false");
        } else if (value instanceof CharSequence) {
            writeJsonString(out, value.toString());
        } else if (PyCompat.isInt(value)) {
            out.append(PyCompat.bigInt(value).toString());
        } else if (value instanceof BigDecimal || value instanceof Double || value instanceof Float) {
            out.append(floatJson(((Number) value).doubleValue()));
        } else if (value instanceof Map) {
            writeJsonObject(out, (Map<?, ?>) value);
        } else if (value instanceof Collection) {
            writeJsonArray(out, (Collection<?>) value);
        } else {
            throw new IllegalArgumentException(
                    "Object of type " + value.getClass().getSimpleName() + " is not JSON serializable");
        }
    }

    private static void writeJsonObject(StringBuilder out, Map<?, ?> map) {
        Map<String, Object> byKey = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            byKey.put(jsonKey(entry.getKey()), entry.getValue());
        }
        List<String> keys = new ArrayList<>(byKey.keySet());
        keys.sort(Routing::compareCodePoints);
        out.append('{');
        boolean first = true;
        for (String key : keys) {
            if (!first) {
                out.append(", ");
            }
            first = false;
            writeJsonString(out, key);
            out.append(": ");
            writeJson(out, byKey.get(key));
        }
        out.append('}');
    }

    private static void writeJsonArray(StringBuilder out, Collection<?> items) {
        out.append('[');
        boolean first = true;
        for (Object item : items) {
            if (!first) {
                out.append(", ");
            }
            first = false;
            writeJson(out, item);
        }
        out.append(']');
    }

    private static String jsonKey(Object key) {
        if (key instanceof String) {
            return (String) key;
        }
        if (key == null) {
            return "null";
        }
        if (key instanceof Boolean) {
            return ((Boolean) key) ? "true" : "false";
        }
        return key.toString();
    }

    /** Python sorts str keys by code point; Java String.compareTo compares UTF-16 units. */
    private static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** Python {@code py_encode_basestring} (ensure_ascii=False): escape quote, backslash and C0 controls only. */
    private static void writeJsonString(StringBuilder out, String text) {
        out.append('"');
        for (int k = 0; k < text.length(); k++) {
            char c = text.charAt(k);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }

    private static String floatJson(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "Infinity" : "-Infinity";
        }
        return PyCompat.repr(value);
    }
}
