/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/template/service_config_container.py (module-level functions).
 *
 * <p>Platform-wide container spec catalog (container templates). The table rows are the source of truth; runtime
 * templates bind them through {@code main_container_id} / {@code sidecar_container_ids}. The table only has container
 * spec columns (container_id/name/image/.../data/timestamps): template metadata (template_name/description/enabled)
 * lives in {@code data._meta}, and the API primary key {@code template_id} is the unique column
 * {@code container_id} (no uuid, to avoid adding a column). Backward compatibility: the API/frontend may still carry
 * the wire form in {@code data.config_sync.containers}; template create/update extracts it into the table and strips
 * it from data. Container templates have their own REST CRUD ({@code /v1/container-templates}).
 *
 * <p>Functions that touch the database are instance methods taking the {@link DbHandler} like Python; pure helpers
 * are static.
 *
 * @since 2026-12-18
 */
@Component
public class ServiceConfigContainer {
    /** Table name of the container catalog. */
    static final String TABLE = TemplateModels.SERVICE_CONFIG_CONTAINER_TABLE_DEF.tableName();

    /** Table name of the runtime (service config) templates. */
    static final String SVC_TPL_TABLE = TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Upper bound of "list everything" scans. */
    static final int LIST_ALL_CAP = 10_000;

    /** Key of the template metadata inside the data JSON column (the table has no columns for it). */
    static final String META_KEY = "_meta";

    static final String RESTART_POLICY_COLUMN = TemplateModels.SERVICE_CONFIG_CONTAINER_RESTART_POLICY_COLUMN;

    /** DB JSON column to wire camelCase key. */
    static final List<Map.Entry<String, String>> JSON_WIRE_KEYS = List.of(
            Map.entry("ports", "ports"),
            Map.entry("env", "env"),
            Map.entry("env_from", "envFrom"),
            Map.entry("resources", "resources"),
            Map.entry("volume_mounts", "volumeMounts"),
            Map.entry("security_context", "securityContext"),
            Map.entry("command", "command"),
            Map.entry("args", "args"),
            Map.entry("readiness_probe", "readinessProbe"),
            Map.entry(RESTART_POLICY_COLUMN, "restartPolicy"));

    private static final String DEFAULT_PULL_POLICY = "IfNotPresent";
    private static final String CONTAINER_ID = "container_id";
    private static final String TEMPLATE_NAME = "template_name";
    private static final String ENABLED = "enabled";

    private final Clock clock;

    /**
     * Creates the component.
     *
     * @param clock clock provider (defaults to {@link Clock#systemUTC()} when no bean exists)
     */
    public ServiceConfigContainer(ObjectProvider<Clock> clock) {
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    // ------------------------------------------------------------------ pure helpers

    /** Python {@code _g}: dict lookup with a default for missing keys. */
    static Object g(Map<String, ?> row, String key, Object defaultValue) {
        if (row == null || !row.containsKey(key)) {
            return defaultValue;
        }
        return row.get(key);
    }

    static Object g(Map<String, ?> row, String key) {
        return g(row, key, null);
    }

    /** Reads the template metadata {@code data._meta} (template_name/description/enabled) as a copy. */
    static Map<String, Object> metaOf(Map<String, ?> row) {
        if (!(g(row, "data") instanceof Map<?, ?> data)) {
            return new LinkedHashMap<>();
        }
        if (data.get(META_KEY) instanceof Map<?, ?> meta) {
            return copyMap(meta);
        }
        return new LinkedHashMap<>();
    }

    /** Merges the template metadata into the data dictionary (keeps config_sync and other keys). */
    static Map<String, Object> mergeMeta(Object data, Map<String, Object> meta) {
        Map<String, Object> base = data instanceof Map<?, ?> map ? copyMap(map) : new LinkedHashMap<>();
        base.put(META_KEY, meta);
        return base;
    }

    /**
     * Takes the wire list out of {@code data.config_sync.containers}.
     *
     * @param data template data blob
     * @return wire containers that have a truthy container_id
     */
    public static List<Map<String, Object>> extractWireContainers(Object data) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(data instanceof Map<?, ?> dataMap)) {
            return out;
        }
        if (!(dataMap.get("config_sync") instanceof Map<?, ?> sync)) {
            return out;
        }
        if (!(sync.get("containers") instanceof List<?> containers)) {
            return out;
        }
        for (Object item : containers) {
            if (item instanceof Map<?, ?> container && truthy(container.get(CONTAINER_ID))) {
                out.add(copyMap(container));
            }
        }
        return out;
    }

    /**
     * Removes {@code config_sync.containers} from data, keeping scopes/_meta and other metadata.
     *
     * @param data template data blob
     * @return stripped data, empty when nothing remains or data is not a dictionary
     */
    public static Optional<Map<String, Object>> stripContainersFromData(Object data) {
        if (!(data instanceof Map<?, ?> dataMap)) {
            return Optional.empty();
        }
        Map<String, Object> out = copyMap(dataMap);
        if (out.get("config_sync") instanceof Map<?, ?> sync) {
            Map<String, Object> syncOut = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : sync.entrySet()) {
                if (!"containers".equals(entry.getKey())) {
                    syncOut.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            if (!syncOut.isEmpty()) {
                out.put("config_sync", syncOut);
            } else {
                out.remove("config_sync");
            }
        }
        return out.isEmpty() ? Optional.empty() : Optional.of(out);
    }

    /**
     * Converts a config_sync wire container into DB row fields (without timestamps).
     *
     * @param wire wire container
     * @return row fields
     * @throws IllegalArgumentException when container_id is missing
     */
    public static Map<String, Object> wireToRow(Map<String, ?> wire) {
        String cid = text(wire.get(CONTAINER_ID)).strip();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("container_id is required");
        }
        Object pull = firstTruthy(wire.get("imagePullPolicy"), wire.get("image_pull_policy"), DEFAULT_PULL_POLICY);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(CONTAINER_ID, cid);
        row.put("name", pyStr(firstTruthy(wire.get("name"), "agent")));
        row.put("image", text(wire.get("image")));
        row.put("image_pull_policy", pyStr(pull));
        for (Map.Entry<String, String> keys : JSON_WIRE_KEYS) {
            String dbKey = keys.getKey();
            String wireKey = keys.getValue();
            if (wire.containsKey(wireKey)) {
                row.put(dbKey, wire.get(wireKey));
            } else if (wire.containsKey(dbKey)) {
                row.put(dbKey, wire.get(dbKey));
            } else {
                row.put(dbKey, null);
            }
        }
        // Extension field: the wire may carry data; otherwise write None (same triad as template/resource tables).
        row.put("data", wire.get("data") instanceof Map<?, ?> data ? copyMap(data) : null);
        return row;
    }

    /**
     * Converts a DB row into a config_sync wire container (without _meta: the runtime needs no template metadata).
     *
     * @param row DB row
     * @return wire container
     */
    public static Map<String, Object> rowToWire(Map<String, ?> row) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put(CONTAINER_ID, text(g(row, CONTAINER_ID)));
        wire.put("name", pyStr(firstTruthy(g(row, "name"), "agent")));
        wire.put("image", text(g(row, "image")));
        wire.put("imagePullPolicy", pyStr(firstTruthy(g(row, "image_pull_policy"), DEFAULT_PULL_POLICY)));
        for (Map.Entry<String, String> keys : JSON_WIRE_KEYS) {
            Object value = g(row, keys.getKey());
            if (value != null) {
                wire.put(keys.getValue(), value);
            }
        }
        // The data column is Manager-internal bookkeeping (_meta / deployment_default, used by "re-import default
        // configuration" on the management plane) and never leaves it: the runtime container wire whitelist has no
        // data (its presence is a 400 VALIDATION), which would reject the whole config_sync.
        return wire;
    }

    /**
     * Container ids referenced by a template row (main + sidecars, de-duplicated, order kept).
     *
     * @param row runtime template row
     * @return container ids
     */
    public static List<String> referencedContainerIds(Map<String, ?> row) {
        List<String> ids = new ArrayList<>();
        if (g(row, "main_container_id") instanceof String main && !main.strip().isEmpty()) {
            ids.add(main.strip());
        }
        if (g(row, "sidecar_container_ids") instanceof List<?> side) {
            for (Object item : side) {
                if (item instanceof String text && !text.strip().isEmpty() && !ids.contains(text.strip())) {
                    ids.add(text.strip());
                }
            }
        }
        return ids;
    }

    /**
     * Builds a full catalog row (with default {@code _meta}) from a wire container.
     *
     * @param wire wire container
     * @return row fields without timestamps
     */
    public static Map<String, Object> buildWireContainerRow(Map<String, ?> wire) {
        Map<String, Object> row = wireToRow(wire);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(TEMPLATE_NAME, defaultTemplateNameOfWire(wire, (String) row.get(CONTAINER_ID),
                (String) row.get("name")));
        meta.put("description", wire.get("description"));
        meta.put(ENABLED, wire.get(ENABLED) == null ? Boolean.TRUE : truthy(wire.get(ENABLED)));
        row.put("data", mergeMeta(row.get("data"), meta));
        return row;
    }

    /**
     * Wire imports often lack _meta: wire.template_name, then the wire name, then the container name, then
     * container_id.
     */
    static String defaultTemplateNameOfWire(Map<String, ?> wire, String containerId, String name) {
        for (String key : List.of(TEMPLATE_NAME, "name")) {
            String value = text(wire.get(key)).strip();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return fallbackName(containerId, name);
    }

    /**
     * Default name of a stored row: _meta.template_name, then the row name, then the given name, then
     * container_id (Python's non-dict branch: DB rows are ORM objects there).
     */
    static String defaultTemplateNameOfRow(Map<String, ?> row, String containerId, String name) {
        String value = text(metaOf(row).get(TEMPLATE_NAME)).strip();
        if (!value.isEmpty()) {
            return value;
        }
        value = text(g(row, "name")).strip();
        if (!value.isEmpty()) {
            return value;
        }
        return fallbackName(containerId, name);
    }

    private static String fallbackName(String containerId, String name) {
        String value = (name == null ? "" : name).strip();
        if (!value.isEmpty()) {
            return value;
        }
        return (containerId == null ? "" : containerId).strip();
    }

    /**
     * Projects a catalog row into the {@code ServiceConfigContainerOut} dictionary (field order of the model).
     *
     * @param row catalog row
     * @param referenceCount number of runtime templates binding it
     * @return output dictionary
     */
    static Map<String, Object> containerRowToOut(Map<String, ?> row, int referenceCount) {
        Map<String, Object> meta = metaOf(row);
        String cid = text(g(row, CONTAINER_ID));
        String cname = pyStr(firstTruthy(g(row, "name"), "agent"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", g(row, "id", 0));
        // The API primary key equals container_id (the table has no separate template_id column).
        out.put("template_id", cid);
        out.put(TEMPLATE_NAME, defaultTemplateNameOfRow(row, cid, cname));
        out.put("description", meta.get("description"));
        out.put(CONTAINER_ID, cid);
        out.put("name", cname);
        out.put("image", text(g(row, "image")));
        out.put("image_pull_policy", pyStr(firstTruthy(g(row, "image_pull_policy"), DEFAULT_PULL_POLICY)));
        out.put("ports", listOrNull(g(row, "ports")));
        out.put("env", listOrNull(g(row, "env")));
        out.put("env_from", listOrNull(g(row, "env_from")));
        out.put("resources", mapOrNull(g(row, "resources")));
        out.put("volume_mounts", listOrNull(g(row, "volume_mounts")));
        out.put("security_context", mapOrNull(g(row, "security_context")));
        out.put("command", listOrNull(g(row, "command")));
        out.put("args", listOrNull(g(row, "args")));
        out.put("readiness_probe", mapOrNull(g(row, "readiness_probe")));
        // Only effective when assembled as an init container (regular containers follow the pod restartPolicy).
        Object restart = g(row, RESTART_POLICY_COLUMN);
        out.put("restart_policy", restart instanceof String ? restart : null);
        out.put("reference_count", referenceCount);
        out.put(ENABLED, meta.containsKey(ENABLED) ? truthy(meta.get(ENABLED)) : Boolean.TRUE);
        out.put("data", mapOrNull(g(row, "data")));
        out.put("created_at", isoDatetime(g(row, "created_at")));
        out.put("updated_at", isoDatetime(g(row, "updated_at")));
        return out;
    }

    /** Case-insensitive search over container_id, template name, description and image. */
    static boolean matchesSearch(Map<String, ?> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        Map<String, Object> meta = metaOf(row);
        List<String> fields = List.of(
                text(g(row, CONTAINER_ID, "")),
                text(meta.get(TEMPLATE_NAME)),
                text(meta.get("description")),
                text(g(row, "image", "")));
        return fields.stream().anyMatch(field -> field.toLowerCase(Locale.ROOT).contains(needle));
    }

    // ------------------------------------------------------------------ DB helpers

    /**
     * UPSERTs wire containers into the table by container_id (existing _meta metadata is not overwritten).
     *
     * @param handler DB handler
     * @param wires wire containers
     */
    public void upsertWireContainers(DbHandler handler, List<? extends Map<String, ?>> wires) {
        OffsetDateTime now = utcNow();
        for (Map<String, ?> wire : wires) {
            Map<String, Object> row = wireToRow(wire);
            Map<String, Object> key = Map.of(CONTAINER_ID, row.get(CONTAINER_ID));
            Optional<Map<String, Object>> existing = handler.get(TABLE, key);
            if (existing.isEmpty()) {
                Map<String, Object> payload = buildWireContainerRow(wire);
                payload.put("created_at", now);
                payload.put("updated_at", now);
                handler.create(TABLE, payload);
            } else {
                Map<String, Object> payload = new LinkedHashMap<>(row);
                // Keep the catalog entry's template metadata (data._meta) instead of the wire's; legacy rows without
                // a template_name get a default name so the list/editor does not stay blank.
                Map<String, Object> existingMeta = metaOf(existing.get());
                if (text(existingMeta.get(TEMPLATE_NAME)).strip().isEmpty()) {
                    existingMeta.put(TEMPLATE_NAME, defaultTemplateNameOfWire(wire, pyStr(row.get(CONTAINER_ID)),
                            text(firstTruthy(g(existing.get(), "name"), row.get("name")))));
                }
                if (!existingMeta.containsKey(ENABLED)) {
                    existingMeta.put(ENABLED, Boolean.TRUE);
                }
                payload.put("data", mergeMeta(payload.get("data"), existingMeta));
                payload.put("updated_at", now);
                handler.update(TABLE, key, payload);
            }
        }
    }

    /**
     * Loads wire containers by id; missing ids are absent from the result.
     *
     * @param handler DB handler
     * @param containerIds container ids
     * @return container_id to wire container, in id order
     */
    public Map<String, Map<String, Object>> loadWiresByIds(DbHandler handler, Collection<String> containerIds) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (String cid : containerIds) {
            if (cid == null || cid.isEmpty() || out.containsKey(cid)) {
                continue;
            }
            Optional<Map<String, Object>> row = handler.get(TABLE, Map.of(CONTAINER_ID, cid));
            row.ifPresent(found -> out.put(cid, rowToWire(found)));
        }
        return out;
    }

    /**
     * Loads the wire containers referenced by a template, without overrides.
     *
     * @param handler DB handler
     * @param templateRow runtime template row
     * @return wire containers in reference order
     */
    public List<Map<String, Object>> loadWiresForTemplate(DbHandler handler, Map<String, ?> templateRow) {
        return loadWiresForTemplate(handler, templateRow, null);
    }

    /**
     * Loads the wire containers referenced by a template; falls back to {@code data.config_sync.containers} when the
     * table has none of them (legacy transition).
     *
     * <p>{@code containerOverrides}: target wires not yet persisted (container_id to wire) replace the stored value
     * by id; ids not yet in the table (created inline in the same request) are added directly.
     *
     * @param handler DB handler
     * @param templateRow runtime template row
     * @param containerOverrides overrides, may be null
     * @return wire containers in reference order
     */
    public List<Map<String, Object>> loadWiresForTemplate(DbHandler handler, Map<String, ?> templateRow,
            Map<String, ? extends Map<String, Object>> containerOverrides) {
        List<String> ids = referencedContainerIds(templateRow);
        Map<String, Map<String, Object>> byId = loadWiresByIds(handler, ids);
        List<Map<String, Object>> wires = new ArrayList<>();
        if (!byId.isEmpty()) {
            for (String cid : ids) {
                if (byId.containsKey(cid)) {
                    wires.add(byId.get(cid));
                }
            }
        } else {
            // Legacy: not migrated to the table yet, the JSON can still be read.
            wires = extractWireContainers(g(templateRow, "data"));
        }
        if (containerOverrides == null || containerOverrides.isEmpty()) {
            return wires;
        }
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Map<String, Object> wire : wires) {
            merged.put(pyStr(wire.get(CONTAINER_ID)), wire);
        }
        merged.putAll(containerOverrides);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String cid : ids) {
            if (merged.containsKey(cid)) {
                out.add(merged.get(cid));
            }
        }
        return out;
    }

    /**
     * Image of the template's main container, read from the catalog (legacy inline JSON as fallback).
     *
     * @param handler DB handler
     * @param templateRow runtime template row
     * @return the image, empty when unset
     */
    public Optional<String> mainImageFromTable(DbHandler handler, Map<String, ?> templateRow) {
        if (!(g(templateRow, "main_container_id") instanceof String main) || main.strip().isEmpty()) {
            return Optional.empty();
        }
        String mainId = main.strip();
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of(CONTAINER_ID, mainId));
        if (row.isEmpty()) {
            // Legacy fallback
            for (Map<String, Object> container : extractWireContainers(g(templateRow, "data"))) {
                if (text(container.get(CONTAINER_ID)).equals(mainId)) {
                    String image = text(container.get("image")).strip();
                    return image.isEmpty() ? Optional.empty() : Optional.of(image);
                }
            }
            return Optional.empty();
        }
        String image = text(g(row.get(), "image")).strip();
        return image.isEmpty() ? Optional.empty() : Optional.of(image);
    }

    /**
     * Looks up a container template row by its business key container_id.
     *
     * @param handler DB handler
     * @param containerId container id
     * @return the row, empty when missing or the id is blank
     */
    public Optional<Map<String, Object>> loadRowByContainerId(DbHandler handler, String containerId) {
        String cid = (containerId == null ? "" : containerId).strip();
        if (cid.isEmpty()) {
            return Optional.empty();
        }
        return handler.get(TABLE, Map.of(CONTAINER_ID, cid));
    }

    /**
     * Counts the runtime templates that bind the container template (main or sidecar, de-duplicated).
     *
     * @param handler DB handler
     * @param containerId container id
     * @return number of referencing templates
     */
    public int countReferencingTemplates(DbHandler handler, String containerId) {
        String cid = (containerId == null ? "" : containerId).strip();
        if (cid.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Map<String, Object> row : handler.listRecords(SVC_TPL_TABLE, Map.of(), LIST_ALL_CAP, 0)) {
            if (referencedContainerIds(row).contains(cid)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Lists the template_id of the runtime templates binding the container template (main or sidecar).
     *
     * @param handler DB handler
     * @param containerId container id
     * @return template ids (non-empty only)
     */
    public List<String> listReferencingTemplateIds(DbHandler handler, String containerId) {
        String cid = (containerId == null ? "" : containerId).strip();
        List<String> out = new ArrayList<>();
        if (cid.isEmpty()) {
            return out;
        }
        for (Map<String, Object> row : handler.listRecords(SVC_TPL_TABLE, Map.of(), LIST_ALL_CAP, 0)) {
            if (referencedContainerIds(row).contains(cid)) {
                String tid = text(g(row, "template_id"));
                if (!tid.isEmpty()) {
                    out.add(tid);
                }
            }
        }
        return out;
    }

    /**
     * Runtime template Out projection: briefs of the bound container templates (main first, sidecars after).
     *
     * <p>Only references that resolve in the container catalog are returned; the legacy inline
     * {@code data.config_sync} form is not projected.
     *
     * @param handler DB handler
     * @param templateRow runtime template row
     * @return briefs ({@code container_id, template_id, template_name, image})
     */
    public List<Map<String, Object>> boundContainerBriefs(DbHandler handler, Map<String, ?> templateRow) {
        List<Map<String, Object>> briefs = new ArrayList<>();
        for (String cid : referencedContainerIds(templateRow)) {
            Optional<Map<String, Object>> row = loadRowByContainerId(handler, cid);
            if (row.isEmpty()) {
                continue;
            }
            Map<String, Object> brief = new LinkedHashMap<>();
            brief.put(CONTAINER_ID, cid);
            brief.put("template_id", text(g(row.get(), CONTAINER_ID)));
            brief.put(TEMPLATE_NAME, defaultTemplateNameOfRow(row.get(), cid, text(g(row.get(), "name"))));
            brief.put("image", text(g(row.get(), "image")));
            briefs.add(brief);
        }
        return briefs;
    }

    /**
     * Python {@code utc_now()}.
     *
     * @return the current UTC time
     */
    OffsetDateTime utcNow() {
        return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC));
    }

    // ------------------------------------------------------------------ Python-semantics helpers

    /**
     * Python {@code iso_datetime}: ISO-8601 with a trailing {@code Z} for UTC; naive values are taken as UTC.
     * Delegates to {@link Utils#isoDatetime(Object)} so JDBC timestamps are read as the UTC wall clock.
     *
     * @param value datetime-like value or null
     * @return ISO text or null
     */
    static String isoDatetime(Object value) {
        return Utils.isoDatetime(value);
    }

    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0;
        }
        if (value instanceof CharSequence text) {
            return text.length() > 0;
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    /** Python {@code a or b or ...}: the first truthy value, else the last one. */
    static Object firstTruthy(Object... values) {
        for (Object value : values) {
            if (truthy(value)) {
                return value;
            }
        }
        return values[values.length - 1];
    }

    /** Python {@code str(value)}. */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean flag) {
            return flag ? "True" : "False";
        }
        return value.toString();
    }

    /** Python {@code str(value or "")}. */
    static String text(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    static Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    private static Object listOrNull(Object value) {
        return value instanceof List<?> ? value : null;
    }

    private static Object mapOrNull(Object value) {
        return value instanceof Map<?, ?> ? value : null;
    }
}
