/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.ExecutionGuardBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateOut;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateUpdateBody;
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
 * Port of manager_server/core/template/execution_guard_template.py.
 *
 * <p>Business logic of the execution guard templates: CRUD, paged listing with in-memory search and
 * the "reference count" (number of agent templates whose execution_guard slot references the template).
 *
 * @since 2026-12-18
 */
@Service
public class ExecutionGuardTemplateService {
    private final DbHandler handler;
    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param pushTemplateToGateway gateway push and reference-check helpers
     */
    public ExecutionGuardTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    /** Reference count: number of agent templates whose execution_guard slot references a template of this kind. */
    private Map<String, ? extends Number> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(
                handler, Set.of(TemplateSlotSchemas.EXECUTION_GUARD_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(ExecutionGuardTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("enabled", body.enabled());
        row.put("body", ExecutionGuardBody.validateExecutionGuardBody(body.body()));
        row.put("data", body.data());
        return row;
    }

    /**
     * Creates an execution guard template.
     *
     * @param body create body
     * @return created template
     */
    public ExecutionGuardTemplateOut create(ExecutionGuardTemplateCreateBody body) {
        String templateUuid = Utils.newUuid4();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(ExecutionGuardTemplate.TABLE, payload);
        return ExecutionGuardTemplate.rowToOut(created);
    }

    /**
     * Gets a template by id.
     *
     * @param templateId template id
     * @return template, empty when not found
     */
    public Optional<ExecutionGuardTemplateOut> get(String templateId) {
        Map<String, Object> key = Map.of("template_id", templateId);
        Optional<Map<String, Object>> row = handler.get(ExecutionGuardTemplate.TABLE, key);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withCount(row.get(), referenceCounts()));
    }

    private static ExecutionGuardTemplateOut withCount(Map<String, Object> row, Map<String, ? extends Number> counts) {
        return ExecutionGuardTemplate.rowToOut(row, ExecutionGuardTemplate.refCount(counts, row.get("template_id")));
    }

    /**
     * Lists templates with paging, an optional enabled filter, free-text search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(ExecutionGuardTemplateListQuery query) {
        int page = Math.max(ExecutionGuardTemplate.intValue(query.page(), 1), 1);
        int pageSize = Math.min(Math.max(ExecutionGuardTemplate.intValue(query.pageSize(), 20), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, ? extends Number> counts = referenceCounts();
        var orderBy = Common.resolveOrderBy(
                query.sortBy(), query.sortOrder(), ExecutionGuardTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(
                    ExecutionGuardTemplate.TABLE, filters, ExecutionGuardTemplate.LIST_ALL_CAP, 0, orderBy);
            List<ExecutionGuardTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (ExecutionGuardTemplate.matchesSearch(r, searchQuery)) {
                    items.add(withCount(r, counts));
                }
            }
            int offset = (page - 1) * pageSize;
            return ExecutionGuardTemplate.pageResult(
                    ExecutionGuardTemplate.slice(items, offset, pageSize), items.size(), page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(
                ExecutionGuardTemplate.TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(ExecutionGuardTemplate.TABLE, filters);
        List<ExecutionGuardTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(withCount(r, counts));
        }
        return ExecutionGuardTemplate.pageResult(items, total, page, pageSize);
    }

    /**
     * Partially updates a template; only fields explicitly present in the request are written. A present body is
     * re-validated (unknown keys rejected). Disabling a template
     * that is still referenced is rejected. Referencing gateways are patched before the DB write.
     *
     * @param templateId template id
     * @param body update body
     * @return updated template, empty when not found
     */
    public Optional<ExecutionGuardTemplateOut> update(String templateId, ExecutionGuardTemplateUpdateBody body) {
        Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());
        if (updates.containsKey("body")) {
            updates.put("body", ExecutionGuardBody.validateExecutionGuardBody(updates.get("body")));
        }
        Map<String, Object> key = Map.of("template_id", templateId);

        if (updates.isEmpty()) {
            Optional<Map<String, Object>> row = handler.get(ExecutionGuardTemplate.TABLE, key);
            if (row.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(withCount(row.get(), referenceCounts()));
        }

        Optional<Map<String, Object>> existing = handler.get(ExecutionGuardTemplate.TABLE, key);
        if (existing.isEmpty()) {
            return Optional.empty();
        }

        if (Boolean.FALSE.equals(updates.get("enabled"))
                && ExecutionGuardTemplate.truthy(existing.get(), "enabled", true)) {
            pushTemplateToGateway.assertTemplateNotReferenced(
                    handler, templateId, ExecutionGuardTemplate.KIND, "disable");
        }

        pushTemplateToGateway.updateTemplateOnReferencingGateways(
                handler, ExecutionGuardTemplate.KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(ExecutionGuardTemplate.TABLE, key, payload);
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
        if (handler.get(ExecutionGuardTemplate.TABLE, key).isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, ExecutionGuardTemplate.KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, ExecutionGuardTemplate.KIND, templateId);
        return handler.delete(ExecutionGuardTemplate.TABLE, key);
    }
}
