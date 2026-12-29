/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.configcontract.TemplateSpec;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.TableDef;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/session_manager/config_store.py (module-level constants and functions).
 *
 * <p>Config layer (scope rework): template / routing_scope persistence, snapshot and config_sync. The runtime has
 * no separate {@code table_init.py}; this module, {@code link_binding_state}, foundation security,
 * {@code runtime_capabilities} and others define their tables, which {@code main.py} initialises through
 * {@code init_table}. Table structure evolution is frozen: existing columns/indexes/constraints must not change and
 * no upgrade migration is provided; only enabling {@code reserve*} columns or adding whole tables is allowed. See the
 * enterprise database table structure document of the agent-runtime repository
 * ({@code docs/jiuwenswarm-ee/zh/...}).
 *
 * <ul>
 *   <li>Stored in the shared DB (config system-of-record), tables {@code service_config_template} /
 *   {@code service_config_container} (container specs, three-part contract; templates hold main_container_id +
 *   sidecar_container_ids references and pod-level volumes, see {@code container_spec.py}) /
 *   {@code routing_scope} (scope_id / match_index / template_id / routing_rules / expires_at).</li>
 * </ul>
 */
public final class ConfigStoreModule {
    /** v1 is single tenant; the column is kept for EE compatibility. */
    public static final String TENANT_ID = "";

    /**
     * Template table name. Table structure changes must be mirrored in the enterprise database table structure
     * document of the agent-runtime repository.
     */
    public static final String TEMPLATE_TABLE = "service_config_template";

    /** Routing scope table name. */
    public static final String ROUTING_SCOPE_TABLE = "routing_scope";

    /**
     * Reserve column claimed for {@code init_sidecar_container_ids} (table evolution is frozen: existing tables get
     * no new named columns, extensions use the reserve columns). Ordered init-shape sidecar subset as a JSON array;
     * list order = initContainers start order.
     */
    public static final String INIT_SIDECAR_CONTAINER_IDS_COLUMN = "reserve5";

    /** service_config_template table definition. */
    public static final TableDefinition SERVICE_CONFIG_TEMPLATE_TABLE_DEF = new TableDefinition(
            TEMPLATE_TABLE,
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false).defaultValue(""),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false).unique(true),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false).defaultValue(""),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("namespace", "string").length(128).nullable(false)
                            .defaultValue("default"),
                    ColumnDefinition.of("node_name", "string").length(128).nullable(true),
                    // Pod-level securityContext.fsGroup (existing databases need a manual ALTER to add the column).
                    ColumnDefinition.of("fs_group", "integer").nullable(true),
                    ColumnDefinition.of("pod_name", "string").length(128).nullable(false)
                            .defaultValue("agentserver"),
                    ColumnDefinition.of("sse_path", "string").length(128).nullable(false).defaultValue("/sse"),
                    ColumnDefinition.of("kubeconfig", "string").length(512).nullable(true),
                    ColumnDefinition.of("ready_timeout", "integer").nullable(false).defaultValue(300),
                    ColumnDefinition.of("ready_poll_interval", "integer").nullable(false).defaultValue(2),
                    // Three-part contract (container table split): main container reference + sidecar reference
                    // list + pod-level volume definitions. Existing databases need a manual ALTER (the framework
                    // init_table only runs create_all and never adds columns).
                    ColumnDefinition.of("main_container_id", "string").length(100).nullable(true),
                    ColumnDefinition.of("sidecar_container_ids", "json").nullable(true),
                    ColumnDefinition.of("volumes", "json").nullable(true),
                    // Custom pod labels (class A; added to existing databases by ensure_* at startup).
                    ColumnDefinition.of("pod_labels", "json").nullable(true),
                    // Since 2026-09 these four columns share the wire terms (formerly the EE compatibility names
                    // min_idle_services/service_concurrency/service_ttl/session_concurrency; existing databases
                    // must RENAME COLUMN manually).
                    ColumnDefinition.of("min_idle_pods", "integer").nullable(false).defaultValue(0),
                    ColumnDefinition.of("pod_concurrency", "integer").nullable(false).defaultValue(2),
                    ColumnDefinition.of("pod_ttl", "integer").nullable(false).defaultValue(300),
                    ColumnDefinition.of("scope_concurrency", "integer").nullable(false).defaultValue(3),
                    ColumnDefinition.of("session_ttl", "integer").nullable(false).defaultValue(60),
                    // Periodic refresh (class B; added to existing databases by ensure_* at startup).
                    ColumnDefinition.of("periodic_refresh_enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("periodic_refresh_times", "json").nullable(true),
                    ColumnDefinition.of("periodic_refresh_timezone", "string").length(64).nullable(false)
                            .defaultValue("Asia/Shanghai"),
                    // The enabled column was dropped in 2026-09 (lifecycle = existence; existing databases release
                    // first, then DROP).
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))));

    /** routing_scope table definition. */
    public static final TableDefinition ROUTING_SCOPE_TABLE_DEF = new TableDefinition(
            ROUTING_SCOPE_TABLE,
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false).defaultValue(""),
                    ColumnDefinition.of("scope_id", "string").length(128).nullable(false).unique(true),
                    // The column is not named "index" (SQL reserved word).
                    ColumnDefinition.of("match_index", "integer").nullable(false).defaultValue(0),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    // Structured rules stored as-is (wire format; empty list/NULL = wildcard scope).
                    ColumnDefinition.of("routing_rules", "json").nullable(true),
                    ColumnDefinition.of("expires_at", "datetime").nullable(true),
                    // The enabled column was dropped in 2026-09 (lifecycle = existence + expires_at).
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))));

    /** Re-export of the container table definition (tests import it through this module). */
    public static final TableDefinition SERVICE_CONFIG_CONTAINER_TABLE_DEF =
            ContainerSpec.SERVICE_CONFIG_CONTAINER_TABLE_DEF;

    /** Container table name (re-export of {@link ContainerSpec#CONTAINER_TABLE}). */
    public static final String CONTAINER_TABLE = ContainerSpec.CONTAINER_TABLE;

    /**
     * Baseline TTL of the serialization lock (seconds). The watchdog renews every TTL/3: the work inside the lock
     * includes sunset checks, full DB reads/writes and per-scope pushes and can exceed the baseline at scale.
     */
    public static final int CONFIG_SYNC_LOCK_TTL = 60;

    /**
     * Upper bound of the lock hold time (seconds; keeps the watchdog from turning a runaway sync into a permanent
     * lock).
     */
    public static final int CONFIG_SYNC_MAX_HOLD_SEC = 600;

    /** Template field to DB column name (template-level; container-level fields live in the container table). */
    static final Map<String, String> COLUMN_OF = columnOf();

    private static final Logger LOG = LoggerFactory.getLogger(ConfigStoreModule.class);

    private ConfigStoreModule() {
    }

    private static Map<String, String> columnOf() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String name : List.of(
                "template_id", "template_name", "description", "namespace", "node_name", "fs_group",
                "pod_name", "sse_path", "kubeconfig", "ready_timeout", "ready_poll_interval",
                // Since 2026-09 the four columns share the wire terms (identity mapping; formerly the EE
                // compatibility names min_idle_services/service_concurrency/service_ttl/session_concurrency).
                "min_idle_pods", "pod_concurrency", "pod_ttl", "scope_concurrency", "session_ttl",
                "pod_labels", "periodic_refresh_enabled", "periodic_refresh_times", "periodic_refresh_timezone",
                "data")) {
            m.put(name, name);
        }
        return Map.copyOf(m);
    }

    /**
     * Scope to DB row (timestamps are handled by the transactional upsert; expires_at is the routing-scope
     * extension field passed through the three-part payload; enabled is gone, lifecycle = existence).
     *
     * @param scope scope definition
     * @return row columns
     */
    static Map<String, Object> scopeRow(RoutingScopeDef scope) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", TENANT_ID);
        row.put("scope_id", scope.scopeId());
        row.put("match_index", scope.index());
        row.put("template_id", scope.templateId());
        // Raw expression string (empty = wildcard); the JSON column stores a scalar string.
        row.put("routing_rules", scope.expr());
        row.put("expires_at", scope.expiresAt());
        Object data = scope.data();
        row.put("data", data instanceof Map ? data : null);
        return row;
    }

    /**
     * DB row to the Template business object.
     *
     * <p>Single-track hydration (since 2026-09): template-level row columns + container references + volumes join
     * into one canonical. Any referenced container row missing or failing hydration validation gives a WARNING and
     * empty (fail-closed, never silently drop a single sidecar: that would invisibly change deploy_ver). Legacy
     * inline rows without {@code main_container_id} are no longer hydrated (the wire is three-part only; such rows
     * are unconverged leftovers).
     *
     * @param row template table row
     * @param containers container_id to internal spec, or null
     * @return the template, or empty when the row is skipped
     */
    public static Optional<Template> templateFromRow(Map<String, Object> row,
            Map<String, Map<String, Object>> containers) {
        Map<String, Map<String, Object>> byId = containers == null ? Map.of() : containers;
        Object mainCid = row.get("main_container_id");
        Object tid = row.containsKey("template_id") ? row.get("template_id") : "?";
        if (!PyCompat.truthy(mainCid)) {
            LOG.warn("template {} has no main_container_id (legacy inline row, pre-2026-08 split), skipped -- "
                    + "re-send config_sync", PyCompat.repr(tid));
            return Optional.empty();
        }
        Map<String, Object> mainSpec = byId.get(mainCid);
        if (mainSpec == null) {
            LOG.warn("template {} references missing main container {}, skipped",
                    PyCompat.repr(tid), PyCompat.repr(mainCid));
            return Optional.empty();
        }
        Object sidecarRaw = PyCompat.or(row.get("sidecar_container_ids"), List.of());
        List<?> sidecarIds = sidecarRaw instanceof List ? (List<?>) sidecarRaw : List.of();
        List<Map<String, Object>> sidecarSpecs = new ArrayList<>();
        for (Object cid : sidecarIds) {
            Map<String, Object> spec = cid instanceof String ? byId.get(cid) : null;
            if (spec == null) {
                LOG.warn("template {} references missing sidecar container {}, skipped",
                        PyCompat.repr(tid), PyCompat.repr(cid));
                return Optional.empty();
            }
            sidecarSpecs.add(spec);
        }
        // Init-shape marker (ordered subset; existing rows without the column give None = no init sidecar).
        Object initRaw = PyCompat.or(row.get(INIT_SIDECAR_CONTAINER_IDS_COLUMN), List.of());
        List<?> initSidecarIds = initRaw instanceof List ? (List<?>) initRaw : List.of();
        List<Map<String, Object>> initSidecarSpecs = new ArrayList<>();
        for (Object cid : initSidecarIds) {
            Map<String, Object> spec = cid instanceof String ? byId.get(cid) : null;
            if (spec == null || !sidecarIds.contains(cid)) {
                LOG.warn("template {} has invalid init sidecar container {} (missing or not in "
                        + "sidecar_container_ids), skipped", PyCompat.repr(tid), PyCompat.repr(cid));
                return Optional.empty();
            }
            initSidecarSpecs.add(spec);
        }
        Map<String, Map<String, Object>> volumes = ContainerSpec.volumesFromColumn(row.get("volumes"));
        Map<String, Object> kwargs = new LinkedHashMap<>();
        for (String fieldName : TemplateSpec.TEMPLATE_LEVEL_FIELDS) {
            String column = COLUMN_OF.get(fieldName);
            Object value = row.get(column);
            if (TemplateSpec.TEMPLATE_INT_FIELDS.contains(fieldName) && value != null) {
                value = pyInt(value);
            }
            kwargs.put(fieldName, value);
        }
        if (!(kwargs.get("data") instanceof Map)) {
            kwargs.put("data", new LinkedHashMap<String, Object>());
        }
        try {
            kwargs.putAll(TemplateSpec.hydrateContainers(mainSpec, sidecarSpecs, volumes,
                    "template " + PyCompat.repr(tid), initSidecarSpecs));
        } catch (InvalidParams exc) {
            LOG.warn("template {} container hydration failed, skipped", PyCompat.repr(tid), exc);
            return Optional.empty();
        }
        return Optional.of(Template.fromKwargs(kwargs));
    }

    /**
     * Three-part template row: template-level columns + reference columns + volumes column.
     *
     * @param t template
     * @param mainContainerId main container reference
     * @param sidecarContainerIds sidecar references or null
     * @param volumesColumn volumes column value or null
     * @param initSidecarContainerIds ordered init sidecar references or null
     * @return row columns
     */
    public static Map<String, Object> rowFromTemplateSplit(Template t, String mainContainerId,
            List<String> sidecarContainerIds, List<Map<String, Object>> volumesColumn,
            List<String> initSidecarContainerIds) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", TENANT_ID);
        for (String fieldName : TemplateSpec.TEMPLATE_LEVEL_FIELDS) {
            row.put(COLUMN_OF.get(fieldName), templateField(t, fieldName));
        }
        row.put("main_container_id", mainContainerId);
        row.put("sidecar_container_ids",
                sidecarContainerIds != null && !sidecarContainerIds.isEmpty()
                        ? new ArrayList<>(sidecarContainerIds) : null);
        row.put(INIT_SIDECAR_CONTAINER_IDS_COLUMN,
                initSidecarContainerIds != null && !initSidecarContainerIds.isEmpty()
                        ? new ArrayList<>(initSidecarContainerIds) : null);
        row.put("volumes", volumesColumn);
        return row;
    }

    /**
     * Three-part template row without init sidecars.
     *
     * @param t template
     * @param mainContainerId main container reference
     * @param sidecarContainerIds sidecar references or null
     * @param volumesColumn volumes column value or null
     * @return row columns
     */
    public static Map<String, Object> rowFromTemplateSplit(Template t, String mainContainerId,
            List<String> sidecarContainerIds, List<Map<String, Object>> volumesColumn) {
        return rowFromTemplateSplit(t, mainContainerId, sidecarContainerIds, volumesColumn, null);
    }

    /**
     * Result of {@link #templateFromSplitPayload}: the template and the internal volume map.
     *
     * @param template business object
     * @param volumes internal volumes by name (for the volumes column, see {@code volumes_to_column})
     */
    public record SplitTemplate(Template template, Map<String, Map<String, Object>> volumes) {
    }

    /**
     * Three-part template dict (container reference shape) to (Template, internal volume map).
     *
     * <p>Validation/hydration is shared with the Manager pre-save check through
     * {@code foundation.config_contract.template_spec} (issue #203: both sides use one rule set); missing
     * template-level fields are still filled from the Template defaults. The volume map is returned so the caller
     * can store the volumes column.
     *
     * @param templateId template id
     * @param payload template dict
     * @param containersById parsed container specs by id
     * @return template and volumes
     */
    public static SplitTemplate templateFromSplitPayload(String templateId, Map<String, Object> payload,
            Map<String, Map<String, Object>> containersById) {
        TemplateSpec.TemplateSplit split = TemplateSpec.templateSplitKwargs(templateId, payload, containersById);
        return new SplitTemplate(Template.fromKwargs(split.kwargs()), split.volumes());
    }

    /**
     * routing_scope row to RoutingScopeDef; corrupt rows (manual DB edits, ...) are skipped with a warning.
     *
     * @param row routing_scope row
     * @return the scope, or empty when the row is corrupt
     */
    static Optional<RoutingScopeDef> scopeFromRow(Map<String, Object> row) {
        try {
            Object exprRaw = row.get("routing_rules");
            if (exprRaw == null) {
                exprRaw = "";
            }
            if (!(exprRaw instanceof String)) {
                throw new IllegalArgumentException(
                        "routing_rules must be a string expression, got " + pyTypeName(exprRaw));
            }
            if (keyUnsafe(row.containsKey("scope_id") ? row.get("scope_id") : "")) {
                // scope_id goes into several key names: '{'/'}' break the hash-tag slot affinity; skip as corrupt.
                throw new IllegalArgumentException(
                        "scope_id must not contain '{' or '}': " + PyCompat.repr(row.get("scope_id")));
            }
            String expr = (String) exprRaw;
            Object dataRaw = row.get("data");
            @SuppressWarnings("unchecked")
            Map<String, Object> data = dataRaw instanceof Map ? (Map<String, Object>) dataRaw : null;
            Object matchIndex = row.get("match_index");
            return Optional.of(new RoutingScopeDef(
                    pyS(requireColumn(row, "scope_id")),
                    PyCompat.truthy(matchIndex) ? pyInt(matchIndex) : 0,
                    pyS(requireColumn(row, "template_id")),
                    expr,
                    Parser.isPyBlank(expr) ? null : Routing.parseRoutingExpr(expr),
                    parseDatetime(row.get("expires_at")),
                    data));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": the read path tolerates corrupt rows (the write path validates).
            LOG.warn("routing_scope row corrupt, skipped: scope_id={}",
                    PyCompat.repr(row.containsKey("scope_id") ? row.get("scope_id") : "?"), exc);
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Reads a Template field by its Python (snake_case) name (Python {@code getattr(template, name)}).
     *
     * @param t template
     * @param name field name
     * @return field value
     */
    static Object templateField(Template t, String name) {
        switch (name) {
            case "template_id":
                return t.templateId();
            case "template_name":
                return t.templateName();
            case "description":
                return t.description();
            case "data":
                return t.data();
            case "namespace":
                return t.namespace();
            case "node_name":
                return t.nodeName();
            case "fs_group":
                return t.fsGroup();
            case "pod_name":
                return t.podName();
            case "sse_path":
                return t.ssePath();
            case "ready_timeout":
                return t.readyTimeout();
            case "ready_poll_interval":
                return t.readyPollInterval();
            case "kubeconfig":
                return t.kubeconfig();
            case "scope_concurrency":
                return t.scopeConcurrency();
            case "pod_concurrency":
                return t.podConcurrency();
            case "session_ttl":
                return t.sessionTtl();
            case "pod_ttl":
                return t.podTtl();
            case "min_idle_pods":
                return t.minIdlePods();
            case "pod_labels":
                return t.podLabels();
            case "periodic_refresh_enabled":
                return t.periodicRefreshEnabled();
            case "periodic_refresh_times":
                return t.periodicRefreshTimes();
            case "periodic_refresh_timezone":
                return t.periodicRefreshTimezone();
            default:
                throw new IllegalArgumentException("'Template' object has no attribute '" + name + "'");
        }
    }

    private static Object requireColumn(Map<String, Object> row, String column) {
        if (!row.containsKey(column)) {
            throw new IllegalArgumentException("row has no column '" + column + "'");
        }
        return row.get(column);
    }

    /**
     * Python {@code int(value)} for DB values (numbers truncate, numeric strings parse).
     *
     * @param value value
     * @return integer value
     */
    static int pyInt(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            return Integer.parseInt(((String) value).strip());
        }
        throw new IllegalArgumentException("int() argument must be a string or a number, not '"
                + pyTypeName(value) + "'");
    }

    /**
     * Python {@code util.s(value)}: None to "", otherwise {@code str(value)}.
     *
     * @param value value
     * @return string form
     */
    static String pyS(Object value) {
        return Util.s(value);
    }

    /**
     * Python {@code util.key_unsafe(value)}: whether the identifier contains '{' or '}' and cannot go into a Redis
     * key name (the hash tag of the key prefix is delimited by the first brace pair).
     *
     * @param value identifier
     * @return true when unsafe
     */
    static boolean keyUnsafe(Object value) {
        return Util.keyUnsafe(value);
    }

    /**
     * Python {@code util.parse_datetime(value)}: wire/DB time value to naive UTC.
     *
     * @param value null, empty string, date-time object or ISO-8601 string
     * @return naive UTC date-time, or null for null/empty input
     * @throws IllegalArgumentException for other types or malformed strings
     */
    static LocalDateTime parseDatetime(Object value) {
        return Util.parseDatetime(value).orElse(null);
    }

    /**
     * Python {@code type(value).__name__} for JSON values.
     *
     * @param value value
     * @return Python type name
     */
    static String pyTypeName(Object value) {
        if (value == null) {
            return "NoneType";
        }
        if (value instanceof Boolean) {
            return "bool";
        }
        if (value instanceof String) {
            return "str";
        }
        if (value instanceof Map) {
            return "dict";
        }
        if (value instanceof Collection) {
            return "list";
        }
        if (PyCompat.isInt(value)) {
            return "int";
        }
        if (value instanceof Number) {
            return "float";
        }
        return value.getClass().getSimpleName();
    }
}
