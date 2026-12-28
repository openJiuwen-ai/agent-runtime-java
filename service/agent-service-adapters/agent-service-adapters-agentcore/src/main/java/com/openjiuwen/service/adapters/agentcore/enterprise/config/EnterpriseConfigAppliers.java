/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Ports the Python template appliers ({@code apply_models.py}, {@code apply_mcp.py}, {@code
 * apply_permissions.py}) to the shapes the Java harness consumes.
 *
 * <p>The port keeps the Python rules verbatim where the values matter:
 *
 * <ul>
 * <li>a model row's {@code api_key} must not carry an {@code exec:} reference — the database is not a
 * declaration surface, so the value is dropped with a warning instead of resolved; a row that is left
 * without a key, or that misses another connection field, is skipped, because the Java model catalog needs
 * every field;</li>
 * <li>an MCP row is skipped when it is disabled, its {@code mcp_entry} is missing or its name is empty; the
 * transports {@code http} and {@code streamable_http} normalize to {@code streamable-http}; entries dedupe
 * by name with the last one winning, in first-seen order; the local configuration is replaced wholesale,
 * including an empty slot;</li>
 * <li>a permission row applies only when it is enabled and its {@code body} is an object; the body replaces
 * the whole policy.</li>
 * </ul>
 *
 * <p>What the Java harness does not consume yet stays out of the returned value: a model row's custom
 * headers, its timeout and its retry count are read but not applied here.
 * </p>
 *
 * @since 2026-12-22
 */
public final class EnterpriseConfigAppliers {
    private static final Logger LOG = LoggerFactory.getLogger(EnterpriseConfigAppliers.class);

    private static final String EXEC_PREFIX = "exec:";

    /** The react keys the model slot owns; a react template that carries them is ignored on those keys. */
    private static final List<String> REACT_MODEL_KEYS = List.of("model_name", "model_client_config",
            "model_config_obj");

    /** The four advanced config switches, in the order the Python applier writes them. */
    private static final List<String> ADVANCED_SWITCH_KEYS = List.of("progressive_tool_enabled",
            "progressive_tool_optimize", "a4p_enabled", "enable_kv_cache_affinity");

    private EnterpriseConfigAppliers() {
    }

    /** One resolvable model row: the template identifiers and the definition the harness builds the model from. */
    public record ModelEntry(String templateId, String templateName, String alias, Duration timeout,
            ModelDefinition definition) {
    }

    /**
     * Converts one {@code model_template} row; rows without a model name are skipped, an {@code exec:} API
     * key is emptied.
     *
     * <p>Python keeps a model whose key was emptied, because a local model server accepts a keyless call. The
     * Java model catalog requires a key for every model, so such a row cannot become a model here and is
     * skipped with a warning; the other rows of the instance stay usable.
     *
     * @param row the gateway row
     * @return the entry, empty when the row is unusable
     */
    public static Optional<ModelEntry> modelEntry(Map<String, Object> row) {
        if (row == null) {
            return Optional.empty();
        }
        String modelName = text(row.get("model_id"));
        if (modelName.isEmpty()) {
            return Optional.empty();
        }
        String templateId = text(row.get("template_id"));
        String templateName = text(row.get("template_name"));
        String apiKey = text(row.get("api_key"));
        if (apiKey.startsWith(EXEC_PREFIX)) {
            LOG.warn("[enterprise] model template " + label(templateId, templateName)
                    + " api_key looks like an exec: reference; references only support config.yaml — "
                    + "treating it as empty");
            apiKey = "";
        }
        if (apiKey.isEmpty()) {
            LOG.warn("[enterprise] model template " + label(templateId, templateName)
                    + " has no usable api_key; the model catalog requires one — skipping the template");
            return Optional.empty();
        }
        String provider = text(row.get("model_provider"));
        boolean isVerifySsl = pythonBool(row.get("verify_ssl"), false);
        long timeoutSeconds = number(row.get("timeout"), 1800);
        ModelDefinition definition;
        try {
            // The Python enterprise path carries the provider verbatim — no OpenAI default is applied there.
            definition = new ModelDefinition(provider, apiKey, text(row.get("api_base")), modelName, isVerifySsl);
        } catch (IllegalArgumentException error) {
            LOG.warn("[enterprise] model template " + label(templateId, templateName)
                    + " cannot become a model definition — skipping the template: " + error.getMessage());
            return Optional.empty();
        }
        return Optional.of(new ModelEntry(templateId, templateName, templateName,
                Duration.ofSeconds(timeoutSeconds), definition));
    }

    /**
     * Converts every usable row, keeping the caller's order.
     *
     * @param rows the rows to convert, in the caller's order
     * @return the model entries of every usable row
     */
    public static List<ModelEntry> modelEntries(List<Map<String, Object>> rows) {
        List<ModelEntry> entries = new java.util.ArrayList<>();
        for (Map<String, Object> row : rows) {
            modelEntry(row).ifPresent(entries::add);
        }
        return List.copyOf(entries);
    }

    /**
     * Ports {@code mcp_entity_to_server_entry}: the usable server entry of one {@code mcp_template} row.
     *
     * @param row the gateway row
     * @return the normalized entry, empty when the row must be skipped
     */
    public static Optional<Map<String, Object>> mcpServerEntry(Map<String, Object> row) {
        if (row == null) {
            LOG.warn("[enterprise_mcp] skip MCP template: row is missing");
            return Optional.empty();
        }
        String templateId = text(row.get("template_id"));
        if (!pythonBool(row.get("enabled"), true)) {
            return Optional.empty();
        }
        Object rawEntry = row.get("mcp_entry");
        if (!(rawEntry instanceof Map<?, ?> entry)) {
            LOG.warn("[enterprise_mcp] skip MCP template template_id=" + label(templateId, "")
                    + ": mcp_entry missing or not an object");
            return Optional.empty();
        }
        String name = text(((Map<?, ?>) entry).get("name"));
        if (name.isEmpty()) {
            LOG.warn("[enterprise_mcp] skip MCP template template_id=" + templateId + ": mcp_entry.name is empty");
            return Optional.empty();
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> item : ((Map<?, ?>) entry).entrySet()) {
            normalized.put(String.valueOf(item.getKey()), item.getValue());
        }
        normalized.remove("enabled");
        normalized.put("name", name);
        String transport = text(normalized.get("transport")).toLowerCase(java.util.Locale.ROOT);
        if (!transport.isEmpty()) {
            normalized.put("transport", "http".equals(transport) || "streamable_http".equals(transport)
                    ? "streamable-http" : transport);
        }
        normalized.put("enabled", true);
        return Optional.of(normalized);
    }

    /**
     * Ports {@code apply_mcp}: the normalized entries of every row, deduped by name with the last one
     * winning and the first-seen order kept.
     *
     * @param rows the gateway rows of the MCP slot
     * @return the server entries; an empty slot answers empty, which means the local MCP servers are off
     */
    public static List<Map<String, Object>> mcpServerEntries(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            mcpServerEntry(row).ifPresent(entry -> {
                String name = text(entry.get("name"));
                if (!name.isEmpty()) {
                    byName.put(name, entry);
                }
            });
        }
        return List.copyOf(byName.values());
    }

    /**
     * Ports {@code apply_permissions}: the body of the first enabled template whose {@code body} is an
     * object; the caller replaces the whole policy with it.
     *
     * @param rows the gateway rows of the permissions slot
     * @return the body, empty when no template applies
     */
    @SuppressWarnings("unchecked")
    public static Optional<Map<String, Object>> permissionBody(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            if (!pythonBool(row.get("enabled"), true)) {
                continue;
            }
            if (row.get("body") instanceof Map<?, ?> body && !body.isEmpty()) {
                return Optional.of((Map<String, Object>) body);
            }
        }
        return Optional.empty();
    }

    /**
     * Ports {@code embedding_entity_to_config_section}: the first fully populated embedding row.
     *
     * @param rows the gateway rows of the embedding slot
     * @return the embed section, empty when no row applies
     */
    public static Optional<Map<String, Object>> embedSection(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            if (row == null) {
                continue;
            }
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("embed_api_key", text(row.get("api_key")));
            section.put("embed_base_url", text(row.get("api_base")));
            section.put("embed_model", text(row.get("model_id")));
            boolean isComplete = section.values().stream().allMatch(value -> !String.valueOf(value).isEmpty());
            if (isComplete) {
                return Optional.of(section);
            }
        }
        return Optional.empty();
    }

    /**
     * Ports {@code apply_enterprise_react_to_config}: the {@code data} of the first react row, with the
     * model-slot keys removed (the model slot owns them). The caller merges the map into the local react
     * settings; an empty answer means the local settings apply unchanged.
     *
     * @param rows the gateway rows of the react slot
     * @return the react data without the model keys
     */
    public static Optional<Map<String, Object>> reactData(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        Object raw = row == null ? null : row.get("data");
        if (!(raw instanceof Map<?, ?> data) || data.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        data.forEach((key, value) -> result.put(String.valueOf(key), value));
        for (String key : REACT_MODEL_KEYS) {
            if (result.containsKey(key)) {
                LOG.warn("[enterprise_react] dropped model-slot key from react_template.data: {}", key);
                result.remove(key);
            }
        }
        return Optional.of(result);
    }

    /**
     * Ports {@code apply_enterprise_execution_guard_to_config}: the validated body of the first enabled
     * execution guard row, or the code default body when no row applies or the body is invalid (the Python
     * applier always writes a body). The Java harness has no consumer for the guard yet; the body is loaded
     * into the resolved result and is not applied.
     *
     * @param rows the gateway rows of the execution guard slot
     * @return the validated body, or the code default body
     */
    public static Map<String, Object> executionGuardBody(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return defaultExecutionGuardBody();
        }
        Map<String, Object> row = rows.get(0);
        if (row == null || Boolean.FALSE.equals(row.get("enabled"))) {
            return defaultExecutionGuardBody();
        }
        try {
            return validateExecutionGuardBody(row.get("body"));
        } catch (IllegalArgumentException error) {
            LOG.error("[enterprise_execution_guard] invalid body for template_id={}; falling back to code "
                    + "defaults: {}", row.get("template_id"), error.getMessage());
            return defaultExecutionGuardBody();
        }
    }

    /**
     * Returns the code default execution guard body.
     *
     * @return the code default execution guard body, the same values the Python applier uses
     */
    public static Map<String, Object> defaultExecutionGuardBody() {
        Map<String, Object> compact = new LinkedHashMap<>();
        compact.put("enabled", true);
        compact.put("consecutive_threshold", 4);
        compact.put("bailout_threshold", 3);
        Map<String, Object> rail = new LinkedHashMap<>();
        rail.put("enabled", true);
        rail.put("max_retries", 2);
        rail.put("transient_max_retries", 3);
        rail.put("repeat_min_pattern_chars", 2);
        rail.put("repeat_max_pattern_chars", 64);
        rail.put("repeat_min_count", 6);
        rail.put("repeat_min_total_chars", 160);
        rail.put("repeat_window_chars", 1024);
        rail.put("single_char_repeat_count", 90);
        rail.put("tool_loop_compact", compact);
        Map<String, Object> breaker = new LinkedHashMap<>();
        breaker.put("enabled", false);
        breaker.put("warning_threshold", 10);
        breaker.put("critical_threshold", 20);
        breaker.put("global_breaker_threshold", 30);
        breaker.put("unknown_tool_threshold", 10);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model_anomaly_detection_rail", rail);
        body.put("circuit_breaker", breaker);
        return body;
    }

    /**
     * Validates an execution guard body and answers only its allowed fields; throws on any violation.
     *
     * @param raw the execution guard body to validate
     * @return the allowed fields of the body
     * @throws IllegalArgumentException when the body violates a rule
     */
    static Map<String, Object> validateExecutionGuardBody(Object raw) {
        Map<String, Object> body = requireObject(raw, "body");
        requireExactFields(body, Set.of("model_anomaly_detection_rail", "circuit_breaker"), "body");
        Map<String, Object> rail = requireObject(body.get("model_anomaly_detection_rail"),
                "model_anomaly_detection_rail");
        requireExactFields(rail, Set.of("enabled", "max_retries", "transient_max_retries",
                "repeat_min_pattern_chars", "repeat_max_pattern_chars", "repeat_min_count",
                "repeat_min_total_chars", "repeat_window_chars", "single_char_repeat_count",
                "tool_loop_compact"), "model_anomaly_detection_rail");
        Map<String, Object> compact = requireObject(rail.get("tool_loop_compact"), "tool_loop_compact");
        requireExactFields(compact, Set.of("enabled", "consecutive_threshold", "bailout_threshold"),
                "tool_loop_compact");
        int repeatMax = requireInt(rail.get("repeat_max_pattern_chars"), "repeat_max_pattern_chars", 1);
        int repeatMin = requireInt(rail.get("repeat_min_pattern_chars"), "repeat_min_pattern_chars", 1);
        if (repeatMax < repeatMin) {
            throw new IllegalArgumentException("repeat_max_pattern_chars must be >= repeat_min_pattern_chars");
        }
        int repeatCount = requireInt(rail.get("repeat_min_count"), "repeat_min_count", 2);
        int repeatTotal = requireInt(rail.get("repeat_min_total_chars"), "repeat_min_total_chars", 1);
        int singleChar = requireInt(rail.get("single_char_repeat_count"), "single_char_repeat_count", 2);
        int minWindow = Math.max(repeatMax * repeatCount, Math.max(repeatTotal, singleChar));
        int window = requireInt(rail.get("repeat_window_chars"), "repeat_window_chars", 1);
        if (window < minWindow) {
            throw new IllegalArgumentException("repeat_window_chars must be >= " + minWindow);
        }
        Map<String, Object> checkedRail = new LinkedHashMap<>();
        checkedRail.put("enabled", requireBool(rail.get("enabled"), "model_anomaly_detection_rail.enabled"));
        checkedRail.put("max_retries", requireInt(rail.get("max_retries"), "max_retries", 0));
        checkedRail.put("transient_max_retries", requireInt(rail.get("transient_max_retries"),
                "transient_max_retries", 0));
        checkedRail.put("repeat_min_pattern_chars", repeatMin);
        checkedRail.put("repeat_max_pattern_chars", repeatMax);
        checkedRail.put("repeat_min_count", repeatCount);
        checkedRail.put("repeat_min_total_chars", repeatTotal);
        checkedRail.put("repeat_window_chars", window);
        checkedRail.put("single_char_repeat_count", singleChar);
        Map<String, Object> checkedCompact = new LinkedHashMap<>();
        checkedCompact.put("enabled", requireBool(compact.get("enabled"), "tool_loop_compact.enabled"));
        checkedCompact.put("consecutive_threshold", requireInt(compact.get("consecutive_threshold"),
                "consecutive_threshold", 2));
        checkedCompact.put("bailout_threshold", requireInt(compact.get("bailout_threshold"), "bailout_threshold",
                0));
        checkedRail.put("tool_loop_compact", checkedCompact);
        Map<String, Object> breaker = requireObject(body.get("circuit_breaker"), "circuit_breaker");
        requireExactFields(breaker, Set.of("enabled", "warning_threshold", "critical_threshold",
                "global_breaker_threshold", "unknown_tool_threshold"), "circuit_breaker");
        int warning = requireInt(breaker.get("warning_threshold"), "warning_threshold", 1);
        int critical = requireInt(breaker.get("critical_threshold"), "critical_threshold", 1);
        if (critical < warning) {
            throw new IllegalArgumentException("critical_threshold must be >= warning_threshold");
        }
        Map<String, Object> checkedBreaker = new LinkedHashMap<>();
        checkedBreaker.put("enabled", requireBool(breaker.get("enabled"), "circuit_breaker.enabled"));
        checkedBreaker.put("warning_threshold", warning);
        checkedBreaker.put("critical_threshold", critical);
        checkedBreaker.put("global_breaker_threshold", requireInt(breaker.get("global_breaker_threshold"),
                "global_breaker_threshold", 1));
        checkedBreaker.put("unknown_tool_threshold", requireInt(breaker.get("unknown_tool_threshold"),
                "unknown_tool_threshold", 1));
        Map<String, Object> checked = new LinkedHashMap<>();
        checked.put("model_anomaly_detection_rail", checkedRail);
        checked.put("circuit_breaker", checkedBreaker);
        return checked;
    }

    /**
     * Ports {@code apply_enterprise_advanced_config_to_config}: the four switches, code defaults first and
     * the columns of the first enabled advanced config row on top. The Java harness has no config item for
     * these switches yet; the map is loaded into the resolved result and is not applied.
     *
     * @param rows the gateway rows of the advanced config slot
     * @return the four switches
     */
    public static Map<String, Boolean> advancedConfigSwitches(List<Map<String, Object>> rows) {
        Map<String, Boolean> switches = new LinkedHashMap<>();
        switches.put("progressive_tool_enabled", true);
        switches.put("progressive_tool_optimize", false);
        switches.put("a4p_enabled", false);
        switches.put("enable_kv_cache_affinity", false);
        if (rows == null || rows.isEmpty()) {
            return switches;
        }
        Map<String, Object> row = rows.get(0);
        if (row == null || Boolean.FALSE.equals(row.get("enabled"))) {
            return switches;
        }
        for (String key : ADVANCED_SWITCH_KEYS) {
            if (row.containsKey(key)) {
                switches.put(key, pythonBool(row.get(key), false));
            }
        }
        return switches;
    }

    private static Map<String, Object> requireObject(Object value, String where) {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException(where + " must be an object");
        }
        Map<String, Object> map = new LinkedHashMap<>();
        raw.forEach((key, item) -> map.put(String.valueOf(key), item));
        return map;
    }

    private static void requireExactFields(Map<String, Object> value, Set<String> allowed, String where) {
        for (String field : allowed) {
            if (!value.containsKey(field)) {
                throw new IllegalArgumentException(where + " is missing fields: " + field);
            }
        }
        for (String field : value.keySet()) {
            if (!allowed.contains(field)) {
                throw new IllegalArgumentException(where + " contains unknown fields: " + field);
            }
        }
    }

    private static boolean requireBool(Object value, String name) {
        if (!(value instanceof Boolean isParsed)) {
            throw new IllegalArgumentException(name + " must be a boolean");
        }
        return isParsed;
    }

    private static int requireInt(Object value, String name, int minimum) {
        if (!(value instanceof Number number) || !(value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte)) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        long parsed = number.longValue();
        if (parsed < minimum || parsed > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(name + " must be >= " + minimum);
        }
        return (int) parsed;
    }

    /**
     * Python's {@code bool()}: a non-empty string is true, a non-zero number is true.
     *
     * @param value the value to interpret
     * @param isFallbackValue the value used when {@code value} is not a string or a number
     * @return whether the value is true
     */
    static boolean pythonBool(Object value, boolean isFallbackValue) {
        if (value == null) {
            return isFallbackValue;
        }
        if (value instanceof Boolean isParsed) {
            return isParsed;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0D;
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        return isFallbackValue;
    }

    private static String label(String templateId, String templateName) {
        String label = !templateName.isEmpty() ? templateName : templateId;
        return label.isEmpty() ? "?" : label;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static long number(Object value, long fallback) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.strip());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}
