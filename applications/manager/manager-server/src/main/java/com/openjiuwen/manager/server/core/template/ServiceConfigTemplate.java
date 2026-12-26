/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateOut;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Component;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/service_config_template.py (module-level functions).
 *
 * <p>Business logic of the service config (Runtime) template. Container specs are no longer inlined: a template
 * only binds container templates ({@code main_container_id} / {@code sidecar_container_ids}); the Out projection
 * returns the {@code bound_containers} binding summary, and create/update validate that the bindings exist.
 * Legacy compatibility: the {@code data.config_sync.containers} wire is still extracted into the container table
 * (transition for importing old files). The service itself is {@link ServiceConfigTemplateService}.
 *
 * @since 2026-12-18
 */
@Component
public class ServiceConfigTemplate {
    /** Python {@code _TABLE}. */
    static final String TABLE = TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _SERVICE_RESOURCE_TABLE}. */
    static final String SERVICE_RESOURCE_TABLE = InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName();

    /** Python {@code _LIST_ALL_CAP}. */
    static final int LIST_ALL_CAP = 10_000;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "description", "updated_at");

    /** Mapper that validates row dicts into the output model and dumps models (snake_case wire names). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final ServiceConfigContainer serviceConfigContainer;

    /**
     * Creates the module bean.
     *
     * @param serviceConfigContainer container template helpers
     */
    public ServiceConfigTemplate(ServiceConfigContainer serviceConfigContainer) {
        this.serviceConfigContainer = serviceConfigContainer;
    }

    /**
     * Python {@code _g(row, key, default)}: {@code getattr(row, key, default)} on a row dict.
     *
     * @param row row dict
     * @param key column name
     * @param defaultValue value when the key is absent
     * @return the value (possibly null when present as null)
     */
    static Object g(Map<String, ?> row, String key, Object defaultValue) {
        return row.containsKey(key) ? row.get(key) : defaultValue;
    }

    /**
     * Python {@code _g(row, key)}.
     *
     * @param row row dict
     * @param key column name
     * @return the value or null
     */
    static Object g(Map<String, ?> row, String key) {
        return row.get(key);
    }

    /**
     * Python {@code _assert_service_config_deletable}: refuse deletion while instance service resources still
     * reference the template.
     *
     * @param handler database handler
     * @param templateId template id
     * @throws TemplateInUseError {@code runtime_referenced_by_services} when references exist
     */
    void assertServiceConfigDeletable(DbHandler handler, String templateId) {
        String tid = templateId == null ? "" : templateId.strip();
        if (tid.isEmpty()) {
            return;
        }
        long grantCount = handler.countRecords(SERVICE_RESOURCE_TABLE, Map.of("ref_template_id", tid));
        if (grantCount > 0) {
            throw new TemplateInUseError("runtime_referenced_by_services", (int) grantCount,
                    "cannot delete template: " + grantCount + " instance service "
                            + "resource reference(s) exist, remove grants first");
        }
    }

    /**
     * Python {@code _matches_search}: case-insensitive match on id, name, description and the main image.
     *
     * @param row template row
     * @param query search text
     * @param mainImage main container image or null
     * @return whether the row matches
     */
    static boolean matchesSearch(Map<String, Object> row, String query, String mainImage) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        List<String> fields = List.of(
                strOrEmpty(g(row, "template_id", "")),
                strOrEmpty(g(row, "template_name", "")),
                strOrEmpty(g(row, "description", "")),
                strOrEmpty(mainImage));
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code _as_int}.
     *
     * @param value raw value
     * @param defaultValue value when {@code value} is None
     * @return integer value
     */
    static int asInt(Object value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        return Integer.parseInt(String.valueOf(value).strip());
    }

    /**
     * Python {@code row_to_out}: projects a template row to the API output model.
     *
     * @param handler database handler
     * @param row template row
     * @return output model
     */
    public ServiceConfigTemplateOut rowToOut(DbHandler handler, Map<String, Object> row) {
        Object sidecarIds = g(row, "sidecar_container_ids");
        if (sidecarIds != null && !(sidecarIds instanceof List)) {
            sidecarIds = null;
        }
        Object initSidecarIds = g(row, TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN);
        if (initSidecarIds != null && !(initSidecarIds instanceof List)) {
            initSidecarIds = null;
        }
        List<Map<String, Object>> briefs = serviceConfigContainer.boundContainerBriefs(handler, row);
        Object volumes = g(row, "volumes");
        Object podLabels = g(row, "pod_labels");
        Object refreshTimes = g(row, "periodic_refresh_times");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("template_id", String.valueOf(row.get("template_id")));
        out.put("template_name", row.get("template_name"));
        out.put("description", row.get("description"));
        out.put("namespace", strOr(g(row, "namespace", "default"), "default"));
        out.put("node_name", g(row, "node_name"));
        out.put("fs_group", g(row, "fs_group"));
        out.put("pod_name", strOr(g(row, "pod_name", "agentserver"), "agentserver"));
        out.put("sse_path", strOr(g(row, "sse_path", "/sse"), "/sse"));
        out.put("kubeconfig", g(row, "kubeconfig"));
        out.put("ready_timeout", asInt(g(row, "ready_timeout"), 300));
        out.put("ready_poll_interval", asInt(g(row, "ready_poll_interval"), 2));
        out.put("main_container_id", g(row, "main_container_id"));
        out.put("sidecar_container_ids", sidecarIds);
        out.put("init_sidecar_container_ids", initSidecarIds);
        out.put("volumes", volumes instanceof List ? volumes : null);
        out.put("pod_labels", podLabels instanceof Map<?, ?> labels ? new LinkedHashMap<>(labels) : Map.of());
        out.put("main_image", serviceConfigContainer.mainImageFromTable(handler, row).orElse(null));
        out.put("bound_containers", briefs);
        out.put("min_idle_pods", asInt(g(row, "min_idle_pods"), 0));
        out.put("pod_concurrency", asInt(g(row, "pod_concurrency"), 2));
        out.put("pod_ttl", asInt(g(row, "pod_ttl"), 300));
        out.put("message_timeout", asInt(g(row, "message_timeout"), 600));
        out.put("scope_concurrency", asInt(g(row, "scope_concurrency"), 3));
        out.put("session_ttl", asInt(g(row, "session_ttl"), 60));
        out.put("periodic_refresh_enabled", truthy(g(row, "periodic_refresh_enabled", false)));
        out.put("periodic_refresh_times", refreshTimes instanceof List<?> times ? new ArrayList<>(times) : List.of());
        out.put("periodic_refresh_timezone", strOr(g(row, "periodic_refresh_timezone"), "Asia/Shanghai"));
        out.put("enabled", truthy(g(row, "enabled", true)));
        // data no longer echoes the container list (bindings are expressed by bound_containers); only metadata
        // such as scopes / source_template_id is kept for the import/export round trip.
        out.put("data", stripWireContainersIfAny(g(row, "data")).orElse(null));
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return OUT_MAPPER.convertValue(out, ServiceConfigTemplateOut.class);
    }

    /**
     * Python {@code _strip_wire_containers_if_any}: the Out projection no longer inlines the container list;
     * legacy {@code data.config_sync.containers} is stripped from the response.
     *
     * @param data raw {@code data} column
     * @return the data dict without inline containers, or empty when it is not a dict (Python None)
     */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> stripWireContainersIfAny(Object data) {
        if (!(data instanceof Map<?, ?> dataMap)) {
            return Optional.empty();
        }
        Object sync = dataMap.get("config_sync");
        if (!(sync instanceof Map<?, ?> syncMap) || !syncMap.containsKey("containers")) {
            return Optional.of((Map<String, Object>) dataMap);
        }
        return ServiceConfigContainer.stripContainersFromData(data);
    }

    /**
     * Python {@code _split_body_data}: (inline container wires, data without the inline containers).
     *
     * @param data body {@code data}
     * @return entry of wires and stripped data (the value may be null)
     */
    static Map.Entry<List<Map<String, Object>>, Map<String, Object>> splitBodyData(Object data) {
        List<Map<String, Object>> wires = ServiceConfigContainer.extractWireContainers(data);
        return new AbstractMap.SimpleEntry<>(wires, ServiceConfigContainer.stripContainersFromData(data).orElse(null));
    }

    /**
     * Python {@code _assert_bound_containers_exist}: before create/update, the bound container templates (main +
     * sidecars) must exist in the container catalog.
     *
     * <p>Arguments are the <b>merged</b> target values (update = existing row + this update), otherwise updating
     * only the init markers would miss the bound sidecar list and be rejected by mistake. {@code pending}: inline
     * container ids submitted in the same request that are stored only after the push succeeds; they count as
     * existing.
     *
     * @param handler database handler
     * @param mainContainerId merged main container id
     * @param sidecarContainerIds merged sidecar container ids
     * @param initSidecarContainerIds merged init sidecar markers
     * @param pending container ids treated as existing (may be null)
     * @throws IllegalArgumentException when a binding is missing or the init markers are invalid
     */
    void assertBoundContainersExist(DbHandler handler, Object mainContainerId, Object sidecarContainerIds,
            Object initSidecarContainerIds, Set<String> pending) {
        Set<String> pendingIds = pending == null ? Set.of() : pending;
        if (mainContainerId instanceof String main && !main.strip().isEmpty()) {
            if (!exists(handler, pendingIds, main.strip())) {
                throw new IllegalArgumentException("bound main container template not found: " + main.strip());
            }
        }
        if (sidecarContainerIds instanceof List<?> sidecars) {
            for (Object sid : sidecars) {
                if (sid instanceof String text && !text.strip().isEmpty() && !exists(handler, pendingIds,
                        text.strip())) {
                    throw new IllegalArgumentException(
                            "bound sidecar container template not found: " + text.strip());
                }
            }
        }
        // The initContainer markers are assembly slots of the bound sidecars (an ordered subset); out-of-range or
        // duplicate references are always rejected.
        if (initSidecarContainerIds instanceof List<?> initSidecars) {
            Set<String> bound = new HashSet<>();
            if (sidecarContainerIds instanceof Collection<?> sidecars) {
                for (Object sid : sidecars) {
                    if (sid instanceof String text && !text.strip().isEmpty()) {
                        bound.add(text.strip());
                    }
                }
            }
            List<String> normalized = new ArrayList<>();
            for (Object sid : initSidecars) {
                if (!(sid instanceof String text) || text.strip().isEmpty()) {
                    throw new IllegalArgumentException("init_sidecar_container_ids entries must be non-empty strings");
                }
                normalized.add(text.strip());
            }
            if (new HashSet<>(normalized).size() != normalized.size()) {
                throw new IllegalArgumentException(
                        "init_sidecar_container_ids has duplicates: " + pyRepr(initSidecars));
            }
            for (String sid : normalized) {
                if (!bound.contains(sid)) {
                    throw new IllegalArgumentException("init_sidecar_container_ids entry " + pyRepr(sid)
                            + " must also be listed in sidecar_container_ids");
                }
            }
        }
    }

    private boolean exists(DbHandler handler, Set<String> pending, String cid) {
        return pending.contains(cid) || serviceConfigContainer.loadRowByContainerId(handler, cid).isPresent();
    }

    /**
     * Python {@code model_dump(mode="json")} of a model.
     *
     * @param model model
     * @return JSON-shaped dict
     */
    static Map<String, Object> dump(Object model) {
        return OUT_MAPPER.convertValue(model, MAP_TYPE);
    }

    /**
     * Python {@code repr()} of a string or a list of strings.
     *
     * @param value value
     * @return Python-style repr
     */
    static String pyRepr(Object value) {
        if (value instanceof String text) {
            String escaped = text.replace("\\", "\\\\");
            // Python picks double quotes when the text has a single quote and no double quote.
            if (text.contains("'") && !text.contains("\"")) {
                return "\"" + escaped + "\"";
            }
            return "'" + escaped.replace("'", "\\'") + "'";
        }
        if (value instanceof List<?> list) {
            List<String> parts = new ArrayList<>(list.size());
            for (Object item : list) {
                parts.add(item == null ? "None" : pyRepr(item));
            }
            return "[" + String.join(", ", parts) + "]";
        }
        return String.valueOf(value);
    }

    /** Python {@code str(value or default)}. */
    private static String strOr(Object value, String defaultValue) {
        return truthy(value) ? String.valueOf(value) : defaultValue;
    }

    /** Python {@code str(value or "")}. */
    private static String strOrEmpty(Object value) {
        return strOr(value, "");
    }

    /**
     * Python truthiness of a database value.
     *
     * @param value value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        return A2aOutboundTemplate.truthy(value);
    }
}
