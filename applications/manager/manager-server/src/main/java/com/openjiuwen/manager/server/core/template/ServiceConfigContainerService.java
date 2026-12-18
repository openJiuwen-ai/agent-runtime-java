/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.RESTART_POLICY_COLUMN;
import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.SVC_TPL_TABLE;
import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.TABLE;
import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.g;
import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.pyStr;
import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.text;
import static com.openjiuwen.manager.server.core.template.ServiceConfigContainer.truthy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/template/service_config_container.py (class {@code ServiceConfigContainerService}).
 *
 * <p>Container template CRUD (API primary key {@code template_id} = unique column {@code container_id}).
 *
 * @since 2026-12-18
 */
@Service
public class ServiceConfigContainerService {
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of("container_id", "updated_at");

    private static final Set<String> SPEC_KEYS = Set.of(
            "image", "image_pull_policy", "ports", "env", "env_from",
            "resources", "volume_mounts", "security_context",
            "command", "args", "readiness_probe", "restart_policy");

    private static final List<String> META_FIELDS = List.of("template_name", "description", "enabled");

    private static final String CONTAINER_ID = "container_id";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final DbHandler handler;
    private final ServiceConfigContainer containers;
    private final ObjectProvider<PushTemplateToRuntime> pushTemplateToRuntime;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param containers container catalog helpers
     * @param pushTemplateToRuntime runtime push helpers (resolved lazily, like the Python function-level import)
     */
    public ServiceConfigContainerService(DbHandler handler, ServiceConfigContainer containers,
            ObjectProvider<PushTemplateToRuntime> pushTemplateToRuntime) {
        this.handler = handler;
        this.containers = containers;
        this.pushTemplateToRuntime = pushTemplateToRuntime;
    }

    private Map<String, Object> outMap(Map<String, Object> row) {
        int refCount = containers.countReferencingTemplates(handler, text(g(row, CONTAINER_ID)));
        return ServiceConfigContainer.containerRowToOut(row, refCount);
    }

    private ServiceConfigContainerOut out(Map<String, Object> row) {
        return MAPPER.convertValue(outMap(row), ServiceConfigContainerOut.class);
    }

    /**
     * Creates a container template.
     *
     * @param body create body
     * @return the created template
     * @throws IllegalArgumentException when the container_id already exists
     */
    public ServiceConfigContainerOut create(ServiceConfigContainerCreateBody body) {
        String cid = body.containerId().strip();
        if (handler.get(TABLE, Map.of(CONTAINER_ID, cid)).isPresent()) {
            throw new IllegalArgumentException("container_id already exists: " + cid);
        }
        OffsetDateTime now = containers.utcNow();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("template_name", body.templateName());
        meta.put("description", body.description());
        meta.put("enabled", truthy(body.enabled()));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(CONTAINER_ID, cid);
        payload.put("name", ServiceConfigContainer.firstTruthy(body.name(), "agent"));
        payload.put("image", ServiceConfigContainer.firstTruthy(body.image(), ""));
        payload.put("image_pull_policy", ServiceConfigContainer.firstTruthy(body.imagePullPolicy(), "IfNotPresent"));
        payload.put("ports", plain(body.ports()));
        payload.put("env", plain(body.env()));
        payload.put("env_from", plain(body.envFrom()));
        payload.put("resources", plain(body.resources()));
        payload.put("volume_mounts", plain(body.volumeMounts()));
        payload.put("security_context", plain(body.securityContext()));
        payload.put("command", plain(body.command()));
        payload.put("args", plain(body.args()));
        payload.put("readiness_probe", plain(body.readinessProbe()));
        payload.put(RESTART_POLICY_COLUMN, plain(body.restartPolicy()));
        payload.put("data", ServiceConfigContainer.mergeMeta(plain(body.data()), meta));
        payload.put("created_at", now);
        payload.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return out(created);
    }

    /**
     * Reads a container template.
     *
     * @param templateId template id (= container_id)
     * @return the template, empty when missing
     */
    public Optional<ServiceConfigContainerOut> get(String templateId) {
        return handler.get(TABLE, Map.of(CONTAINER_ID, templateId)).map(this::out);
    }

    /**
     * Lists container templates with filtering, sorting and paging.
     *
     * @param query list query
     * @return {@code items, total, page, page_size}
     */
    public Map<String, Object> listContainers(ServiceConfigContainerListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        // enabled/template_name live in the data._meta JSON, so the DB layer cannot filter or sort on them: load
        // everything and filter/sort in memory (the catalog is small; LIST_ALL_CAP is the safety net).
        var orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(), ALLOWED_SORT_FIELDS);
        String searchQuery = (query.search() == null ? "" : query.search()).strip();
        List<Map<String, Object>> rows = new ArrayList<>(
                handler.listRecords(TABLE, Map.of(), ServiceConfigContainer.LIST_ALL_CAP, 0, orderBy));

        String sortBy = query.sortBy() == null ? "" : query.sortBy().strip();
        if ("template_name".equals(sortBy)) {
            boolean isDesc = "desc".equals((query.sortOrder() == null ? "" : query.sortOrder()).strip()
                    .toLowerCase(Locale.ROOT));
            Comparator<Map<String, Object>> byName = Comparator.comparing(
                    row -> text(ServiceConfigContainer.metaOf(row).get("template_name")));
            rows.sort(isDesc ? byName.reversed() : byName);
        }

        Boolean enabledFilter = query.enabled();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (enabledFilter != null) {
                Map<String, Object> meta = ServiceConfigContainer.metaOf(row);
                boolean enabled = meta.containsKey("enabled") ? truthy(meta.get("enabled")) : true;
                if (enabled != enabledFilter) {
                    continue;
                }
            }
            if (!searchQuery.isEmpty() && !ServiceConfigContainer.matchesSearch(row, searchQuery)) {
                continue;
            }
            // Python (await self._out(r)).model_dump(mode="json"): validated through the Out model.
            items.add(out(row).modelDump());
        }
        int total = items.size();
        int offset = (page - 1) * pageSize;
        int from = Math.min(offset, total);
        int to = Math.min(offset + pageSize, total);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", new ArrayList<>(items.subList(from, to)));
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    /**
     * Updates a container template from a body ({@code body.model_dump(exclude_unset=True)}: only the fields present
     * in the request count, explicit nulls included).
     *
     * @param templateId template id (= container_id)
     * @param body update body
     * @return the updated template, empty when missing
     */
    public Optional<ServiceConfigContainerOut> update(String templateId, ServiceConfigContainerUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a container template ({@code body.model_dump(exclude_unset=True)} semantics).
     *
     * <p>Order: rename guard, preflight of every runtime template that references the container, push of the target
     * state to the Runtime, then the DB write.
     *
     * @param templateId template id (= container_id)
     * @param setFields validated fields that were present in the request, snake_case keys
     * @return the updated template, empty when missing
     * @throws IllegalArgumentException on a blocked rename, a duplicate id or a failed preflight
     */
    public Optional<ServiceConfigContainerOut> update(String templateId, Map<String, Object> setFields) {
        Map<String, Object> updates = new LinkedHashMap<>(setFields);
        if (updates.isEmpty()) {
            return handler.get(TABLE, Map.of(CONTAINER_ID, templateId)).map(this::out);
        }

        Optional<Map<String, Object>> existingRow = handler.get(TABLE, Map.of(CONTAINER_ID, templateId));
        if (existingRow.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = existingRow.get();

        String oldCid = text(g(existing, CONTAINER_ID));
        Object newCid = updates.get(CONTAINER_ID);
        boolean newCidIsRename = false;
        if (newCid instanceof String newText && !newText.strip().isEmpty() && !newText.strip().equals(oldCid)) {
            // A rename would silently break existing bindings (runtime templates reference container_id): reject.
            int refCount = containers.countReferencingTemplates(handler, oldCid);
            if (refCount > 0) {
                throw new IllegalArgumentException("cannot rename container_id: bound by " + refCount
                        + " runtime template(s), unbind them first");
            }
            if (handler.get(TABLE, Map.of(CONTAINER_ID, newText.strip())).isPresent()) {
                throw new IllegalArgumentException("container_id already exists: " + newText.strip());
            }
            newCidIsRename = true;
        }

        // Metadata fields and spec fields are handled separately: the former go to data._meta, the latter to
        // columns.
        Map<String, Object> metaUpdates = new LinkedHashMap<>();
        for (String key : META_FIELDS) {
            if (updates.containsKey(key)) {
                metaUpdates.put(key, updates.remove(key));
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        if (payload.containsKey("restart_policy")) {
            // Schema field name -> reserved column name (see template_models.py for the reserve1 claim).
            payload.put(RESTART_POLICY_COLUMN, payload.remove("restart_policy"));
        }
        if (!metaUpdates.isEmpty()) {
            Map<String, Object> meta = ServiceConfigContainer.metaOf(existing);
            meta.putAll(metaUpdates);
            payload.put("data", ServiceConfigContainer.mergeMeta(g(existing, "data"), meta));
        }
        payload.put("updated_at", containers.utcNow());

        // Target wire (not a rename): shared by the pre-save preflight and "push to Runtime before persisting".
        Map<String, Object> targetWire = null;
        if (!newCidIsRename) {
            Map<String, Object> merged = new LinkedHashMap<>();
            merged.put(CONTAINER_ID, oldCid);
            for (String key : List.of("name", "image", "image_pull_policy", "ports", "env", "env_from", "resources",
                    "volume_mounts", "security_context", "command", "args", "readiness_probe",
                    RESTART_POLICY_COLUMN, "data")) {
                merged.put(key, payload.containsKey(key) ? payload.get(key) : g(existing, key));
            }
            targetWire = ServiceConfigContainer.rowToWire(merged);
        }

        // Runtime templates referencing this container (full table scan + per-row JSON parse, shared by the
        // preflight and the push).
        List<String> referencingTids = new ArrayList<>();
        if (targetWire != null) {
            referencingTids = containers.listReferencingTemplateIds(handler, oldCid);
        }

        // Pre-save preflight (issue #203): run the foundation validation shared with the Runtime config_sync on
        // "the updated container + every runtime template referencing it"; on failure reject without writing the
        // Manager DB.
        boolean specChanged = updates.keySet().stream().anyMatch(SPEC_KEYS::contains);
        if (targetWire != null && specChanged) {
            for (String tid : referencingTids) {
                Optional<Map<String, Object>> templateRow = handler.get(SVC_TPL_TABLE, Map.of("template_id", tid));
                if (templateRow.isEmpty()) {
                    continue;
                }
                List<Map<String, Object>> wires = new ArrayList<>();
                for (Map<String, Object> c : containers.loadWiresForTemplate(handler, templateRow.get())) {
                    wires.add(pyStr(c.get(CONTAINER_ID)).equals(oldCid) ? targetWire : c);
                }
                RuntimeConfigSync.preflightTemplateBinding(templateRow.get(), wires);
            }
        }

        // Push the target state to the Runtime first and persist only after every online instance referencing it
        // accepted (same order as the instance service resources): when the Runtime rejects (409
        // CONFIG_SYNC_BUSY etc.) the Manager DB is untouched, so the page never shows a configuration that did not
        // take effect (issue #7170). A container bound by several runtime templates / instances is de-duplicated
        // per instance, one config_sync per instance.
        if (targetWire != null) {
            PushTemplateToRuntime push = pushTemplateToRuntime.getObject();
            Set<String> jids = new LinkedHashSet<>();
            for (String tid : referencingTids) {
                jids.addAll(push.collectClusterIdsForServiceTemplate(handler, tid));
            }
            Map<String, Map<String, Object>> overrides = new LinkedHashMap<>();
            overrides.put(oldCid, targetWire);
            push.updateServiceTemplateOnReferencingJids(handler, jids, overrides);
        }

        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of(CONTAINER_ID, oldCid), payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        // Rename: the update read-back filters by the old container_id and misses, read the new key instead.
        if (newCidIsRename) {
            row = handler.get(TABLE, Map.of(CONTAINER_ID, pyStr(payload.get(CONTAINER_ID))));
            if (row.isEmpty()) {
                return Optional.empty();
            }
        }
        return Optional.of(out(row.get()));
    }

    /**
     * Deletes a container template.
     *
     * @param templateId template id (= container_id)
     * @return whether a row was deleted
     * @throws IllegalArgumentException when runtime templates still bind it
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of(CONTAINER_ID, templateId));
        if (row.isEmpty()) {
            return false;
        }
        String cid = text(g(row.get(), CONTAINER_ID)).strip();
        // Pre-delete check: reject while runtime templates still bind it (main or sidecar).
        int refCount = containers.countReferencingTemplates(handler, cid);
        if (refCount > 0) {
            throw new IllegalArgumentException("cannot delete container template: bound by " + refCount
                    + " runtime template(s), unbind them first");
        }
        return handler.delete(TABLE, Map.of(CONTAINER_ID, cid));
    }

    /** Converts enums (Literal types) to their JSON wire value; other values pass through. */
    private static Object plain(Object value) {
        if (value instanceof Enum<?>) {
            return MAPPER.convertValue(value, Object.class);
        }
        return value;
    }
}
