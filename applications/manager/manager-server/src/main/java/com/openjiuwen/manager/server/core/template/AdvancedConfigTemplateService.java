/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.AdvancedConfigFields;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/advanced_config_template.py.
 *
 * <p>Business logic of the advanced config templates (four boolean switches plus a free-form data
 * object): CRUD, paged listing with in-memory search and the "reference count" (number of agent templates
 * whose advanced_config slot references the template).
 *
 * @since 2026-12-18
 */
@Service
public class AdvancedConfigTemplateService {
    private final DbHandler handler;
    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param pushTemplateToGateway gateway push and reference-check helpers
     */
    public AdvancedConfigTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    /** Reference count: number of agent templates whose advanced_config slot references a template of this kind. */
    private Map<String, ? extends Number> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(
                handler, Set.of(TemplateSlotSchemas.ADVANCED_CONFIG_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(AdvancedConfigTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("enabled", body.enabled());
        row.put("progressive_tool_enabled", body.progressiveToolEnabled());
        row.put("progressive_tool_optimize", body.progressiveToolOptimize());
        row.put("a4p_enabled", body.a4pEnabled());
        row.put("enable_kv_cache_affinity", body.enableKvCacheAffinity());
        row.put("data", AdvancedConfigFields.validateAdvancedConfigData(body.data()).orElse(null));
        return row;
    }

    /**
     * Creates an advanced config template.
     *
     * @param body create body
     * @return created template
     */
    public AdvancedConfigTemplateOut create(AdvancedConfigTemplateCreateBody body) {
        String templateUuid = Utils.newUuid4();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(AdvancedConfigTemplate.TABLE, payload);
        return AdvancedConfigTemplate.rowToOut(created);
    }

    /**
     * Gets a template by id.
     *
     * @param templateId template id
     * @return template, empty when not found
     */
    public Optional<AdvancedConfigTemplateOut> get(String templateId) {
        Map<String, Object> key = Map.of("template_id", templateId);
        Optional<Map<String, Object>> row = handler.get(AdvancedConfigTemplate.TABLE, key);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withCount(row.get(), referenceCounts()));
    }

    private static AdvancedConfigTemplateOut withCount(Map<String, Object> row, Map<String, ? extends Number> counts) {
        return AdvancedConfigTemplate.rowToOut(row, AdvancedConfigTemplate.refCount(counts, row.get("template_id")));
    }

    /**
     * Lists templates with paging, an optional enabled filter, free-text search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(AdvancedConfigTemplateListQuery query) {
        int page = Math.max(AdvancedConfigTemplate.intValue(query.page(), 1), 1);
        int pageSize = Math.min(Math.max(AdvancedConfigTemplate.intValue(query.pageSize(), 20), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, ? extends Number> counts = referenceCounts();
        var orderBy = Common.resolveOrderBy(
                query.sortBy(), query.sortOrder(), AdvancedConfigTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(
                    AdvancedConfigTemplate.TABLE, filters, AdvancedConfigTemplate.LIST_ALL_CAP, 0, orderBy);
            List<AdvancedConfigTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (AdvancedConfigTemplate.matchesSearch(r, searchQuery)) {
                    items.add(withCount(r, counts));
                }
            }
            int offset = (page - 1) * pageSize;
            return AdvancedConfigTemplate.pageResult(
                    AdvancedConfigTemplate.slice(items, offset, pageSize), items.size(), page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(
                AdvancedConfigTemplate.TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(AdvancedConfigTemplate.TABLE, filters);
        List<AdvancedConfigTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(withCount(r, counts));
        }
        return AdvancedConfigTemplate.pageResult(items, total, page, pageSize);
    }

    /**
     * Partially updates a template; only fields explicitly present in the request are written. Present switches are
     * normalized (each must be a boolean) and a present data value must be an object or null. Disabling a template
     * that is still referenced is rejected. Referencing gateways are patched before the DB write.
     *
     * @param templateId template id
     * @param body update body
     * @return updated template, empty when not found
     */
    public Optional<AdvancedConfigTemplateOut> update(String templateId, AdvancedConfigTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Partially updates a template from the fields explicitly set in the request (Python
     * {@code body.model_dump(exclude_unset=True)} already applied; values are not yet validated).
     *
     * @param templateId template id
     * @param fieldsSet fields explicitly set in the request (explicit nulls kept)
     * @return updated template, empty when not found
     */
    public Optional<AdvancedConfigTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);
        Map<String, Object> boolPatch = new LinkedHashMap<>();
        for (String field : AdvancedConfigFields.ADVANCED_CONFIG_BOOL_FIELDS) {
            if (updates.containsKey(field)) {
                boolPatch.put(field, updates.get(field));
            }
        }
        if (!boolPatch.isEmpty()) {
            updates.putAll(AdvancedConfigFields.normalizeAdvancedConfigSwitches(boolPatch));
        }
        if (updates.containsKey("data")) {
            updates.put("data", AdvancedConfigFields.validateAdvancedConfigData(updates.get("data")).orElse(null));
        }
        Map<String, Object> key = Map.of("template_id", templateId);

        if (updates.isEmpty()) {
            Optional<Map<String, Object>> row = handler.get(AdvancedConfigTemplate.TABLE, key);
            if (row.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(withCount(row.get(), referenceCounts()));
        }

        Optional<Map<String, Object>> existing = handler.get(AdvancedConfigTemplate.TABLE, key);
        if (existing.isEmpty()) {
            return Optional.empty();
        }

        if (Boolean.FALSE.equals(updates.get("enabled"))
                && AdvancedConfigTemplate.truthy(existing.get(), "enabled", true)) {
            pushTemplateToGateway.assertTemplateNotReferenced(
                    handler, templateId, AdvancedConfigTemplate.KIND, "disable");
        }

        pushTemplateToGateway.updateTemplateOnReferencingGateways(
                handler, AdvancedConfigTemplate.KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(AdvancedConfigTemplate.TABLE, key, payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withCount(row.get(), referenceCounts()));
    }

    /**
     * Deletes a template after checking it is not referenced, removing it from referencing gateways first.
     *
     * @param templateId template id
     * @return true when a row was deleted, false when not found
     */
    public boolean delete(String templateId) {
        Map<String, Object> key = Map.of("template_id", templateId);
        if (handler.get(AdvancedConfigTemplate.TABLE, key).isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, AdvancedConfigTemplate.KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, AdvancedConfigTemplate.KIND, templateId);
        return handler.delete(AdvancedConfigTemplate.TABLE, key);
    }
}
