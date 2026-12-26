/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/compressor_model_resolver.py.
 *
 * <p>Resolves the compressor models of a ReAct template: turns the {@code model_template_id} inlined in the body
 * into the inline {@code model} / {@code model_client} config the compressors need.
 *
 * <p>The compressors (dialogue / current_round / round_level) extend {@code PrefixCompactProcessorConfig} and
 * need two inline sub-objects, {@code model} (ModelRequestConfig) and {@code model_client} (ModelClientConfig);
 * when both are missing, the runtime {@code ContextProcessorRail} back-fills the main agent model (see
 * {@code _merge_processors} in agent-core {@code context_processor_rail.py}).
 *
 * <p>This class only does the pure "model_template row to inline config" mapping and the DB lookups; it does not
 * depend on the push module, to avoid a cycle with {@code push_template_to_gateway}.
 *
 * <p>Every DB function exists twice: as a static method taking the {@link DbHandler} explicitly (Python
 * signature) and as an instance method of this bean using the injected handler.
 *
 * @since 2026-12-18
 */
@Component
public class CompressorModelResolver {
    /**
     * Reference scan page size: react_template may have more rows than one page, so it must be scanned page by
     * page, consistent with the paging contract of
     * {@code push_template_to_gateway.count_agent_template_reference_counts}.
     */
    static final int REACT_SCAN_PAGE_SIZE = 500;

    /** The three compressor sub-config keys that call a model (other sub-configs do not call a model). */
    public static final List<String> COMPRESSOR_CONFIG_KEYS = List.of(
            "dialogue_compressor_config",
            "current_round_compressor_config",
            "round_level_compressor_config");

    private static final List<Map.Entry<String, Boolean>> ORDER_BY_ID_ASC = List.of(Map.entry("id", false));

    private static final double DEFAULT_TIMEOUT = 360.0;

    private final DbHandler handler;

    /**
     * Creates the resolver bean.
     *
     * @param handler database handler
     */
    public CompressorModelResolver(DbHandler handler) {
        this.handler = handler;
    }

    /**
     * Inline compressor model configuration (Python returns the tuple {@code (model, model_client)}).
     *
     * @param model ModelRequestConfig dict
     * @param modelClient ModelClientConfig dict
     */
    public record CompressorModel(Map<String, Object> model, Map<String, Object> modelClient) {
    }

    private static String modelTemplateTable() {
        return TemplateModels.MODEL_TEMPLATE_TABLE_DEF.tableName();
    }

    private static String reactTemplateTable() {
        return TemplateModels.REACT_TEMPLATE_TABLE_DEF.tableName();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asDict(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<>();
    }

    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        return true;
    }

    /** Python {@code x or ""}. */
    private static Object orEmpty(Object value) {
        return truthy(value) ? value : "";
    }

    /**
     * Maps one {@code model_template} row to the compressor inline {@code (model, model_client)} config.
     *
     * <p>Follows the field-by-field mapping of agent-core {@code llm_controller._get_model}
     * ({@code core/application/llm_agent/llm_controller.py}):
     * <ul>
     *   <li>{@code model} is a {@code ModelRequestConfig}: {@code model} takes {@code model_id}; the other keys
     *   are passed through from {@code parameters} (JSON dict: temperature / top_p / max_tokens, ...).</li>
     *   <li>{@code model_client} is a {@code ModelClientConfig}: {@code client_provider} is passed through as is
     *   (the runtime Config normalizes provider aliases); {@code api_key / api_base / timeout / verify_ssl /
     *   max_retries / custom_headers} come from the corresponding model template columns.</li>
     * </ul>
     *
     * @param row model_template row
     * @return inline model config
     */
    public static CompressorModel buildCompressorModel(Map<String, Object> row) {
        Map<String, Object> parameters = asDict(row.get("parameters"));
        // parameters is a free pass-through JSON that may still hold a key named "model" (for example after a
        // cross-vendor config import); model_id is written last so it wins and the inline model never
        // mismatches the template model_id / api_base.
        Map<String, Object> model = new LinkedHashMap<>(parameters);
        model.put("model", orEmpty(row.get("model_id")));

        Map<String, Object> modelClient = new LinkedHashMap<>();
        modelClient.put("client_provider", orEmpty(row.get("model_provider")));
        modelClient.put("api_key", orEmpty(row.get("api_key")));
        modelClient.put("api_base", orEmpty(row.get("api_base")));
        Object timeout = row.get("timeout");
        modelClient.put("timeout", timeout != null ? timeout : DEFAULT_TIMEOUT);
        // verify_ssl faithfully passes the model template column through (nullable=False, default=False: False
        // when not configured explicitly).
        modelClient.put("verify_ssl", truthy(row.get("verify_ssl")));
        Object retryCount = row.get("retry_count");
        if (retryCount != null) {
            modelClient.put("max_retries", retryCount);
        }

        Map<String, Object> data = asDict(row.get("data"));
        Object headers = data.get("headers");
        if (headers instanceof Map && !((Map<?, ?>) headers).isEmpty()) {
            modelClient.put("custom_headers", headers);
        }
        return new CompressorModel(model, modelClient);
    }

    /**
     * Collects the {@code model_template_id} references of the three compressor sub-configs of a body.
     *
     * @param body ReAct template body (may be null)
     * @return referenced model template ids (stripped)
     */
    public static Set<String> extractReactModelTemplateIds(Map<String, ?> body) {
        Set<String> out = new LinkedHashSet<>();
        if (body == null) {
            return out;
        }
        Object contextEngine = body.get("context_engine_config");
        if (!(contextEngine instanceof Map)) {
            return out;
        }
        for (String key : COMPRESSOR_CONFIG_KEYS) {
            Object cfg = ((Map<?, ?>) contextEngine).get(key);
            if (!(cfg instanceof Map)) {
                continue;
            }
            Object templateId = ((Map<?, ?>) cfg).get("model_template_id");
            if (templateId instanceof String && !((String) templateId).strip().isEmpty()) {
                out.add(((String) templateId).strip());
            }
        }
        return out;
    }

    /**
     * Returns the resolved body (deep copy): every compressor with a {@code model_template_id} gets
     * {@code model} + {@code model_client} injected and {@code model_template_id} removed.
     *
     * @param handler database handler
     * @param body ReAct template body
     * @return resolved deep copy
     * @throws IllegalArgumentException when a referenced template id does not exist
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> resolveReactBodyModels(DbHandler handler, Map<String, ?> body) {
        Map<String, Object> resolved = (Map<String, Object>) deepCopy(body);
        Object contextEngine = resolved.get("context_engine_config");
        if (!(contextEngine instanceof Map)) {
            return resolved;
        }
        for (String key : COMPRESSOR_CONFIG_KEYS) {
            Object cfgObj = ((Map<String, Object>) contextEngine).get(key);
            if (!(cfgObj instanceof Map)) {
                continue;
            }
            Map<String, Object> cfg = (Map<String, Object>) cfgObj;
            Object templateId = cfg.get("model_template_id");
            if (!(templateId instanceof String) || ((String) templateId).strip().isEmpty()) {
                continue;
            }
            Optional<Map<String, Object>> row = handler.get(
                    modelTemplateTable(), Map.of("template_id", ((String) templateId).strip()));
            if (row.isEmpty()) {
                throw new IllegalArgumentException(
                        "model template " + pyRepr((String) templateId) + " referenced by " + key + " not found");
            }
            CompressorModel built = buildCompressorModel(row.get());
            cfg.put("model", built.model());
            cfg.put("model_client", built.modelClient());
            cfg.remove("model_template_id");
        }
        return resolved;
    }

    /**
     * Instance form of {@link #resolveReactBodyModels(DbHandler, Map)} using the injected handler.
     *
     * @param body ReAct template body
     * @return resolved deep copy
     */
    public Map<String, Object> resolveReactBodyModels(Map<String, ?> body) {
        return resolveReactBodyModels(handler, body);
    }

    /**
     * create/update validation: every {@code model_template_id} referenced by the body must exist.
     *
     * @param handler database handler
     * @param body ReAct template body (may be null)
     * @throws IllegalArgumentException when a referenced template does not exist
     */
    public static void validateReactModelRefs(DbHandler handler, Map<String, ?> body) {
        for (String templateId : extractReactModelTemplateIds(body == null ? Map.of() : body)) {
            if (handler.get(modelTemplateTable(), Map.of("template_id", templateId)).isEmpty()) {
                throw new IllegalArgumentException(
                        "model template " + pyRepr(templateId) + " referenced by react body not found");
            }
        }
    }

    /**
     * Instance form of {@link #validateReactModelRefs(DbHandler, Map)} using the injected handler.
     *
     * @param body ReAct template body (may be null)
     */
    public void validateReactModelRefs(Map<String, ?> body) {
        validateReactModelRefs(handler, body);
    }

    /**
     * Returns the {@code template_id} of every react template whose body references the given
     * {@code model_template_id}.
     *
     * <p>Scans all react_template rows page by page: a single query would silently under-count references when
     * the row count exceeds one page, which would break the model_template delete protection.
     *
     * @param handler database handler
     * @param modelTemplateId model template id
     * @return referencing react template ids (Python returns a list; ids are unique, so an insertion-ordered set
     *     is equivalent)
     */
    public static Set<String> findReactTemplatesReferencingModel(DbHandler handler, String modelTemplateId) {
        String tid = modelTemplateId == null ? "" : modelTemplateId.strip();
        Set<String> out = new LinkedHashSet<>();
        if (tid.isEmpty()) {
            return out;
        }
        int offset = 0;
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(
                    reactTemplateTable(), Map.of(), REACT_SCAN_PAGE_SIZE, offset, ORDER_BY_ID_ASC);
            for (Map<String, Object> row : rows) {
                Object data = row.get("data");
                if (!(data instanceof Map)) {
                    continue;
                }
                if (extractReactModelTemplateIds(asDict(data)).contains(tid)) {
                    Object reactTid = row.get("template_id");
                    String reactId = truthy(reactTid) ? String.valueOf(reactTid).strip() : "";
                    if (!reactId.isEmpty()) {
                        out.add(reactId);
                    }
                }
            }
            if (rows.size() < REACT_SCAN_PAGE_SIZE) {
                return out;
            }
            offset += rows.size();
        }
    }

    /**
     * Instance form of {@link #findReactTemplatesReferencingModel(DbHandler, String)}.
     *
     * @param modelTemplateId model template id
     * @return referencing react template ids
     */
    public Set<String> findReactTemplatesReferencingModel(String modelTemplateId) {
        return findReactTemplatesReferencingModel(handler, modelTemplateId);
    }

    /**
     * Number of react templates referencing the given {@code model_template_id} (delete protection).
     *
     * @param handler database handler
     * @param modelTemplateId model template id
     * @return reference count
     */
    public static int countReactModelReferences(DbHandler handler, String modelTemplateId) {
        return findReactTemplatesReferencingModel(handler, modelTemplateId).size();
    }

    /**
     * Instance form of {@link #countReactModelReferences(DbHandler, String)}.
     *
     * @param modelTemplateId model template id
     * @return reference count
     */
    public int countReactModelReferences(String modelTemplateId) {
        return countReactModelReferences(handler, modelTemplateId);
    }

    /**
     * Counts, for every {@code model_template_id}, how many react templates reference it (same source as the
     * delete protection).
     *
     * <p>One react template counts at most once per model (several compressors referencing the same model count
     * once).
     *
     * @param handler database handler
     * @return model template id to reference count
     */
    public static Map<String, Integer> countReactModelReferenceCounts(DbHandler handler) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        int offset = 0;
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(
                    reactTemplateTable(), Map.of(), REACT_SCAN_PAGE_SIZE, offset, ORDER_BY_ID_ASC);
            for (Map<String, Object> row : rows) {
                Object data = row.get("data");
                if (!(data instanceof Map)) {
                    continue;
                }
                for (String modelId : extractReactModelTemplateIds(asDict(data))) {
                    counts.merge(modelId, 1, Integer::sum);
                }
            }
            if (rows.size() < REACT_SCAN_PAGE_SIZE) {
                return counts;
            }
            offset += rows.size();
        }
    }

    /**
     * Instance form of {@link #countReactModelReferenceCounts(DbHandler)}.
     *
     * @return model template id to reference count
     */
    public Map<String, Integer> countReactModelReferenceCounts() {
        return countReactModelReferenceCounts(handler);
    }

    /** Python {@code copy.deepcopy} for JSON-shaped values (maps and lists are copied, scalars shared). */
    private static Object deepCopy(Object value) {
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(String.valueOf(entry.getKey()), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }

    /** Python {@code repr()} of a string (single quotes unless the text contains a single quote only). */
    static String pyRepr(String value) {
        if (value.contains("'") && !value.contains("\"")) {
            return "\"" + value.replace("\\", "\\\\") + "\"";
        }
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
