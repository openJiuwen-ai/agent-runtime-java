/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/service_config_template.py ({@code ServiceConfigTemplateService}).
 *
 * <p>CRUD of service config (Runtime) templates. Updates are pushed to the online Runtimes that reference the
 * template <b>before</b> they are stored, so a Runtime rejection leaves the Manager database untouched.
 *
 * @since 2026-12-18
 */
@Service
public class ServiceConfigTemplateService {
    private static final String TABLE = ServiceConfigTemplate.TABLE;

    private static final String INIT_SIDECAR_COLUMN = TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN;

    private static final String INIT_SIDECAR_FIELD = "init_sidecar_container_ids";

    private static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    /** Columns copied from the existing row into the update target row. */
    private static final List<String> TARGET_ROW_KEYS = List.of(
            "template_id", "template_name", "description", "enabled",
            "data", "namespace", "node_name", "fs_group", "pod_name",
            "sse_path", "kubeconfig", "ready_timeout",
            "ready_poll_interval", "main_container_id",
            "sidecar_container_ids", INIT_SIDECAR_COLUMN,
            "volumes", "pod_labels",
            "min_idle_pods",
            "pod_concurrency", "pod_ttl", "scope_concurrency",
            "session_ttl", "message_timeout",
            "periodic_refresh_enabled", "periodic_refresh_times",
            "periodic_refresh_timezone");

    /** Update keys that affect the Runtime projection and therefore trigger the save preflight. */
    private static final Set<String> RUNTIME_KEYS = Set.of(
            "main_container_id", "sidecar_container_ids",
            INIT_SIDECAR_FIELD, "volumes",
            "pod_labels",
            "namespace", "node_name", "fs_group", "pod_name", "sse_path",
            "ready_timeout", "ready_poll_interval", "scope_concurrency",
            "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods",
            "message_timeout", "data", "enabled",
            "periodic_refresh_enabled", "periodic_refresh_times",
            "periodic_refresh_timezone");

    private final DbHandler handler;

    private final ServiceConfigTemplate module;

    private final ServiceConfigContainer serviceConfigContainer;

    private final PushTemplateToRuntime pushTemplateToRuntime;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param module module-level helpers of service_config_template.py
     * @param serviceConfigContainer container template helpers
     * @param pushTemplateToRuntime Runtime projection push
     */
    public ServiceConfigTemplateService(DbHandler handler, ServiceConfigTemplate module,
            ServiceConfigContainer serviceConfigContainer, PushTemplateToRuntime pushTemplateToRuntime) {
        this.handler = handler;
        this.module = module;
        this.serviceConfigContainer = serviceConfigContainer;
        this.pushTemplateToRuntime = pushTemplateToRuntime;
    }

    /**
     * Python {@code build_row_for_create}: the template row built from a create body.
     *
     * @param body create body
     * @param templateId new template id
     * @param data {@code data} without inline containers (may be null)
     * @return row values (no timestamps)
     */
    public static Map<String, Object> buildRowForCreate(ServiceConfigTemplateCreateBody body, String templateId,
            Map<String, Object> data) {
        Map<String, Object> b = ServiceConfigTemplate.dump(body);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", b.get("template_name"));
        row.put("description", b.get("description"));
        row.put("namespace", orDefault(b.get("namespace"), "default"));
        row.put("node_name", b.get("node_name"));
        row.put("fs_group", b.get("fs_group"));
        row.put("pod_name", orDefault(b.get("pod_name"), "agentserver"));
        row.put("sse_path", orDefault(b.get("sse_path"), "/sse"));
        row.put("kubeconfig", b.get("kubeconfig"));
        row.put("ready_timeout", b.get("ready_timeout"));
        row.put("ready_poll_interval", b.get("ready_poll_interval"));
        row.put("main_container_id", b.get("main_container_id"));
        row.put("sidecar_container_ids", b.get("sidecar_container_ids"));
        row.put(INIT_SIDECAR_COLUMN, b.get(INIT_SIDECAR_FIELD));
        row.put("volumes", b.get("volumes"));
        Object podLabels = b.get("pod_labels");
        row.put("pod_labels", podLabels instanceof Map<?, ?> labels ? new LinkedHashMap<>(labels)
                : new LinkedHashMap<>());
        row.put("min_idle_pods", b.get("min_idle_pods"));
        row.put("pod_concurrency", b.get("pod_concurrency"));
        row.put("pod_ttl", b.get("pod_ttl"));
        row.put("message_timeout", b.get("message_timeout"));
        row.put("scope_concurrency", b.get("scope_concurrency"));
        row.put("session_ttl", b.get("session_ttl"));
        row.put("periodic_refresh_enabled", ServiceConfigTemplate.truthy(b.get("periodic_refresh_enabled")));
        Object times = b.get("periodic_refresh_times");
        row.put("periodic_refresh_times", times instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>());
        row.put("periodic_refresh_timezone", orDefault(b.get("periodic_refresh_timezone"), DEFAULT_TIMEZONE));
        row.put("enabled", b.get("enabled"));
        row.put("data", data);
        return row;
    }

    /** Python {@code value or default} for a string field. */
    private static Object orDefault(Object value, String defaultValue) {
        return ServiceConfigTemplate.truthy(value) ? value : defaultValue;
    }

    /**
     * Creates a service config template. Inline legacy container wires are upserted into the container catalog,
     * bindings are validated and the template + containers combination is preflighted before storing.
     *
     * @param body create body
     * @return the created template
     */
    public ServiceConfigTemplateOut create(ServiceConfigTemplateCreateBody body) {
        Map<String, Object> dumped = ServiceConfigTemplate.dump(body);
        Map.Entry<List<Map<String, Object>>, Map<String, Object>> split =
                ServiceConfigTemplate.splitBodyData(dumped.get("data"));
        List<Map<String, Object>> wires = split.getKey();
        if (!wires.isEmpty()) {
            serviceConfigContainer.upsertWireContainers(handler, wires);
        }
        module.assertBoundContainersExist(handler, dumped.get("main_container_id"),
                dumped.get("sidecar_container_ids"), dumped.get(INIT_SIDECAR_FIELD), null);
        String templateUuid = Utils.newUuid4();
        Map<String, Object> row = buildRowForCreate(body, templateUuid, split.getValue());
        // Save preflight (issue #203): creation also runs the foundation validation, so a volumes/mount
        // inconsistency is not discovered by the Runtime only after it was stored.
        RuntimeConfigSync.preflightTemplateBinding(row,
                serviceConfigContainer.loadWiresForTemplate(handler, row));
        Object now = Utils.utcNow();
        Map<String, Object> payload = new LinkedHashMap<>(row);
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return module.rowToOut(handler, created);
    }

    /**
     * Imports several templates and their inline container wires atomically (one database transaction).
     *
     * @param bodies create bodies
     * @return the imported templates
     * @throws IllegalStateException when the database is not transactional
     * @throws IllegalArgumentException on conflicting container specs, invalid bindings or an existing record
     */
    public List<ServiceConfigTemplateOut> importTemplates(List<ServiceConfigTemplateCreateBody> bodies) {
        if (!(handler instanceof SQLAlchemyHandler sql) || !hasSessionFactory(sql)) {
            throw new IllegalStateException("Runtime template imports require a transactional database");
        }
        Map<String, Map<String, Object>> containers = new LinkedHashMap<>();
        List<Map<String, Object>> templates = new ArrayList<>();
        List<Map<String, Object>> dumpedBodies = new ArrayList<>();
        for (ServiceConfigTemplateCreateBody body : bodies) {
            Map<String, Object> dumped = ServiceConfigTemplate.dump(body);
            dumpedBodies.add(dumped);
            Map.Entry<List<Map<String, Object>>, Map<String, Object>> split =
                    ServiceConfigTemplate.splitBodyData(dumped.get("data"));
            for (Map<String, Object> wire : split.getKey()) {
                Map<String, Object> container = ServiceConfigContainer.buildWireContainerRow(wire);
                String containerId = String.valueOf(container.get("container_id"));
                Map<String, Object> previous = containers.putIfAbsent(containerId, container);
                if (previous != null && !previous.equals(container)) {
                    throw new IllegalArgumentException("conflicting container specifications: " + containerId);
                }
            }
            templates.add(buildRowForCreate(body, Utils.newUuid4(), split.getValue()));
        }

        Set<String> pendingIds = containers.keySet();
        Map<String, Map<String, Object>> overrides = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : containers.entrySet()) {
            overrides.put(entry.getKey(), ServiceConfigContainer.rowToWire(entry.getValue()));
        }
        for (int i = 0; i < templates.size(); i++) {
            Map<String, Object> dumped = dumpedBodies.get(i);
            Map<String, Object> template = templates.get(i);
            module.assertBoundContainersExist(sql, dumped.get("main_container_id"),
                    dumped.get("sidecar_container_ids"), dumped.get(INIT_SIDECAR_FIELD), pendingIds);
            RuntimeConfigSync.preflightTemplateBinding(template,
                    serviceConfigContainer.loadWiresForTemplate(sql, template, overrides));
        }

        Object now = Utils.utcNow();
        String containerTable = sql.getTable(TemplateModels.SERVICE_CONFIG_CONTAINER_TABLE_DEF.tableName())
                .tableName();
        String templateTable = sql.getTable(TABLE).tableName();
        try {
            sql.inTransaction(status -> {
                for (Map<String, Object> container : containers.values()) {
                    sql.create(containerTable, withTimestamps(container, now));
                }
                for (Map<String, Object> template : templates) {
                    sql.create(templateTable, withTimestamps(template, now));
                }
                return Boolean.TRUE;
            });
        } catch (DataIntegrityViolationException exc) {
            throw new IllegalArgumentException("Runtime template import conflicts with an existing record", exc);
        }

        List<ServiceConfigTemplateOut> result = new ArrayList<>();
        for (Map<String, Object> template : templates) {
            Map<String, Object> saved = sql.get(TABLE, Map.of("template_id", template.get("template_id")))
                    .orElseThrow(() -> new IllegalStateException(
                            "imported template not found: " + template.get("template_id")));
            result.add(module.rowToOut(sql, saved));
        }
        return result;
    }

    private static Map<String, Object> withTimestamps(Map<String, Object> values, Object now) {
        Map<String, Object> out = new LinkedHashMap<>(values);
        out.put("created_at", now);
        out.put("updated_at", now);
        return out;
    }

    /** Python {@code handler.session_factory is not None}: the handler is connected. */
    private static boolean hasSessionFactory(SQLAlchemyHandler sql) {
        try {
            return sql.getTransactionTemplate() != null;
        } catch (IllegalStateException exc) {
            return false;
        }
    }

    /**
     * Reads one template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<ServiceConfigTemplateOut> get(String templateId) {
        return handler.get(TABLE, Map.of("template_id", templateId)).map(row -> module.rowToOut(handler, row));
    }

    /**
     * Lists templates with enabled/namespace filters, in-process search (including the main image) and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(ServiceConfigTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        if (query.namespace() != null) {
            filters.put("namespace", query.namespace());
        }
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                ServiceConfigTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        int offset = (page - 1) * pageSize;
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, ServiceConfigTemplate.LIST_ALL_CAP,
                    0, orderBy);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                String mainImage = serviceConfigContainer.mainImageFromTable(handler, r).orElse(null);
                if (!ServiceConfigTemplate.matchesSearch(r, searchQuery, mainImage)) {
                    continue;
                }
                items.add(ServiceConfigTemplate.dump(module.rowToOut(handler, r)));
            }
            int total = items.size();
            List<Map<String, Object>> pageItems = new ArrayList<>(
                    items.subList(Math.min(offset, total), Math.min(offset + pageSize, total)));
            return pageResult(pageItems, total, page, pageSize);
        }
        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(TABLE, filters);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(ServiceConfigTemplate.dump(module.rowToOut(handler, r)));
        }
        return pageResult(items, total, page, pageSize);
    }

    private static Map<String, Object> pageResult(List<Map<String, Object>> items, long total, int page,
            int pageSize) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    /**
     * Updates a template from a typed body (only the fields set in the request).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when it does not exist
     */
    public Optional<ServiceConfigTemplateOut> update(String templateId, ServiceConfigTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a template (Python {@code body.model_dump(exclude_unset=True)} semantics). The merged target row is
     * preflighted, pushed to every online Runtime that references the template, and only stored once all of them
     * accepted it.
     *
     * @param templateId template id
     * @param fieldsSet fields explicitly set in the request (snake_case keys, explicit nulls kept)
     * @return the updated template or empty when it does not exist
     */
    public Optional<ServiceConfigTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);
        if (updates.isEmpty()) {
            return get(templateId);
        }
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = found.get();

        // Inline container wires submitted with the request (legacy shape) are part of the target state as well:
        // do not write the container table before the Runtime accepts, otherwise a rejection would already have
        // overwritten the container catalog (#7170 would merely move from the template to the container layer).
        Map<String, Map<String, Object>> containerOverrides = new LinkedHashMap<>();
        List<Map<String, Object>> pendingWires = new ArrayList<>();
        if (updates.containsKey("data")) {
            Map.Entry<List<Map<String, Object>>, Map<String, Object>> split =
                    ServiceConfigTemplate.splitBodyData(updates.get("data"));
            pendingWires = split.getKey();
            updates.put("data", split.getValue());
            // Same shape as read back after the upsert (defaults filled, internal bookkeeping data stripped).
            for (Map<String, Object> wire : pendingWires) {
                if (!wire.containsKey("container_id")) {
                    throw new IllegalStateException("inline container wire has no 'container_id'");
                }
                containerOverrides.put(String.valueOf(wire.get("container_id")),
                        ServiceConfigContainer.rowToWire(ServiceConfigContainer.wireToRow(wire)));
            }
        }

        // Validate existence only when this update explicitly changes a binding field.
        if (updates.containsKey("main_container_id") || updates.containsKey("sidecar_container_ids")
                || updates.containsKey(INIT_SIDECAR_FIELD)) {
            module.assertBoundContainersExist(handler,
                    mergedValue(updates, "main_container_id", existing, "main_container_id"),
                    mergedValue(updates, "sidecar_container_ids", existing, "sidecar_container_ids"),
                    mergedValue(updates, INIT_SIDECAR_FIELD, existing, INIT_SIDECAR_COLUMN),
                    containerOverrides.keySet());
        }

        Map<String, Object> payload = new LinkedHashMap<>(updates);
        if (payload.containsKey(INIT_SIDECAR_FIELD)) {
            // Schema field name -> reserved column name (reserve5 claim semantics: see template_models.py).
            payload.put(INIT_SIDECAR_COLUMN, payload.remove(INIT_SIDECAR_FIELD));
        }
        payload.put("updated_at", Utils.utcNow());

        // Target template row (existing row + this update): shared by the save preflight and the
        // "push to the Runtime first, then store" step.
        Map<String, Object> targetRow = new LinkedHashMap<>();
        for (String key : TARGET_ROW_KEYS) {
            targetRow.put(key, existing.get(key));
        }
        targetRow.putAll(updates);
        if (targetRow.containsKey(INIT_SIDECAR_FIELD)) {
            // Normalise to the DB column key (reserve5); the Runtime preflight/push reads by column name.
            targetRow.put(INIT_SIDECAR_COLUMN, targetRow.remove(INIT_SIDECAR_FIELD));
        }

        // Save preflight (issue #203): template-level/binding/volumes changes first run the foundation
        // validation shared with Runtime config_sync; nothing is stored when it fails.
        boolean touchesRuntime = false;
        for (String key : updates.keySet()) {
            if (RUNTIME_KEYS.contains(key)) {
                touchesRuntime = true;
                break;
            }
        }
        if (touchesRuntime) {
            RuntimeConfigSync.preflightTemplateBinding(targetRow,
                    serviceConfigContainer.loadWiresForTemplate(handler, targetRow, containerOverrides));
        }

        // Push the target state to the Runtime first and store it only after every online instance that
        // references it accepted (same order as instance service resources): when a Runtime rejects
        // (409 CONFIG_SYNC_BUSY etc.) the Manager database stays unchanged and the page never shows a
        // configuration that did not take effect (issue #7170).
        pushTemplateToRuntime.updateServiceTemplateOnReferencingRuntimes(handler, templateId, targetRow,
                containerOverrides.isEmpty() ? null : containerOverrides);
        // The Runtime accepted: store the inline containers first, then the template row (same order as the
        // reference direction, so a template reference never dangles).
        if (!pendingWires.isEmpty()) {
            serviceConfigContainer.upsertWireContainers(handler, pendingWires);
        }
        return handler.update(TABLE, Map.of("template_id", templateId), payload)
                .map(row -> module.rowToOut(handler, row));
    }

    /** Python {@code updates.get(field, _g(existing, column))}. */
    private static Object mergedValue(Map<String, Object> updates, String field, Map<String, Object> existing,
            String column) {
        return updates.containsKey(field) ? updates.get(field) : existing.get(column);
    }

    /**
     * Deletes a template unless instance service resources still reference it. The container table is a global
     * catalog: deleting a template does not cascade to container rows (other templates may bind them).
     *
     * @param templateId template id
     * @return whether a row was deleted
     * @throws TemplateInUseError {@code runtime_referenced_by_services} when references exist
     */
    public boolean delete(String templateId) {
        if (handler.get(TABLE, Map.of("template_id", templateId)).isEmpty()) {
            return false;
        }
        module.assertServiceConfigDeletable(handler, templateId);
        return handler.delete(TABLE, Map.of("template_id", Objects.requireNonNull(templateId)));
    }
}
