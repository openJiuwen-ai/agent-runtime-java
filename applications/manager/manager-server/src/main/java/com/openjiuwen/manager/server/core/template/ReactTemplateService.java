/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.ReactTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ReactTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ReactTemplateOut;
import com.openjiuwen.manager.server.schemas.ReactTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/react_template.py.
 *
 * <p>Business logic of the ReAct run-strategy templates: CRUD, paged listing with in-memory search and
 * the "reference count" (number of agent templates whose react slot references the template).
 *
 * @since 2026-12-18
 */
@Service
public class ReactTemplateService {
    private static final Logger LOG = LoggerFactory.getLogger(ReactTemplateService.class);

    private final DbHandler handler;
    private final PushTemplateToGateway pushTemplateToGateway;
    private final CompressorModelResolver compressorModelResolver;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param pushTemplateToGateway gateway push and reference-check helpers
     * @param compressorModelResolver validator of model template references inside a react body
     */
    public ReactTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway,
            CompressorModelResolver compressorModelResolver) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
        this.compressorModelResolver = compressorModelResolver;
    }

    /** Reference count: number of agent templates whose react slot references a template of this kind. */
    private Map<String, ? extends Number> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(
                handler, Set.of(TemplateSlotSchemas.REACT_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(ReactTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("enabled", body.enabled());
        row.put("data", body.body() != null ? body.body() : new LinkedHashMap<String, Object>());
        return row;
    }

    /**
     * Creates a react template after checking that every referenced model template exists.
     *
     * @param body create body
     * @return created template
     */
    public ReactTemplateOut create(ReactTemplateCreateBody body) {
        compressorModelResolver.validateReactModelRefs(handler, body.body());
        String templateUuid = Utils.newUuid4();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(ReactTemplate.TABLE, payload);
        return ReactTemplate.rowToOut(created);
    }

    /**
     * Gets a template by id.
     *
     * @param templateId template id
     * @return template, empty when not found
     */
    public Optional<ReactTemplateOut> get(String templateId) {
        Map<String, Object> key = Map.of("template_id", templateId);
        Optional<Map<String, Object>> row = handler.get(ReactTemplate.TABLE, key);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withCount(row.get(), referenceCounts()));
    }

    private static ReactTemplateOut withCount(Map<String, Object> row, Map<String, ? extends Number> counts) {
        return ReactTemplate.rowToOut(row, ReactTemplate.refCount(counts, row.get("template_id")));
    }

    /**
     * Lists templates with paging, an optional enabled filter, free-text search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(ReactTemplateListQuery query) {
        int page = Math.max(ReactTemplate.intValue(query.page(), 1), 1);
        int pageSize = Math.min(Math.max(ReactTemplate.intValue(query.pageSize(), 20), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, ? extends Number> counts = referenceCounts();
        var orderBy = Common.resolveOrderBy(
                query.sortBy(), query.sortOrder(), ReactTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(
                    ReactTemplate.TABLE, filters, ReactTemplate.LIST_ALL_CAP, 0, orderBy);
            List<ReactTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (ReactTemplate.matchesSearch(r, searchQuery)) {
                    items.add(withCount(r, counts));
                }
            }
            int offset = (page - 1) * pageSize;
            return ReactTemplate.pageResult(
                    ReactTemplate.slice(items, offset, pageSize), items.size(), page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(
                ReactTemplate.TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(ReactTemplate.TABLE, filters);
        List<ReactTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(withCount(r, counts));
        }
        return ReactTemplate.pageResult(items, total, page, pageSize);
    }

    /**
     * Partially updates a template. The DB is written first and referencing gateways are pushed afterwards; a push
     * failure is only logged.
     *
     * @param templateId template id
     * @param body update body
     * @return updated template, empty when not found
     */
    public Optional<ReactTemplateOut> update(String templateId, ReactTemplateUpdateBody body) {
        Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());
        // An explicit null for template_name / enabled counts as "not provided": both columns are NOT NULL, so
        // writing None would either fail the DB write or silently disable the template. description is nullable and
        // an explicit null clears it, so it must not be dropped. body is the whole core configuration and cannot be
        // cleared; an explicit null or an empty object is likewise treated as not provided.
        updates.entrySet().removeIf(e -> e.getValue() == null
                && ("template_name".equals(e.getKey()) || "enabled".equals(e.getKey())));
        Object bodyUpdate = updates.get("body");
        if (bodyUpdate == null || bodyUpdate instanceof Map && ((Map<?, ?>) bodyUpdate).isEmpty()) {
            updates.remove("body");
        }
        Map<String, Object> key = Map.of("template_id", templateId);

        if (updates.isEmpty()) {
            Optional<Map<String, Object>> row = handler.get(ReactTemplate.TABLE, key);
            if (row.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(withCount(row.get(), referenceCounts()));
        }

        Optional<Map<String, Object>> existing = handler.get(ReactTemplate.TABLE, key);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        // Same contract as the other template kinds: disabling a template that is still referenced is rejected
        // outright, so the run strategy of referencing agents never silently stops applying.
        if (Boolean.FALSE.equals(updates.get("enabled")) && ReactTemplate.truthy(existing.get(), "enabled", true)) {
            pushTemplateToGateway.assertTemplateNotReferenced(handler, templateId, ReactTemplate.KIND, "disable");
        }
        if (updates.get("body") instanceof Map) {
            compressorModelResolver.validateReactModelRefs(handler, asMap(updates.get("body")));
        }

        // Write the DB first, then push to gateways: the DB is the source of truth, so a failed write leaves the
        // gateways unchanged (consistent); a failed push is only logged and not rolled back - the DB already holds
        // the new configuration and a retried update or a full sync converges.
        Map<String, Object> mdbUpdates = new LinkedHashMap<>(updates);
        Object bodyValue = mdbUpdates.remove("body");
        if (bodyValue != null) {
            mdbUpdates.put("data", bodyValue);
        }
        mdbUpdates.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(ReactTemplate.TABLE, key, mdbUpdates);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        try {
            pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, ReactTemplate.KIND, templateId, updates);
        } catch (RuntimeException exc) {
            // Mirrors the Python "except Exception": a push failure must not fail the already committed update.
            LOG.warn("[react_template] push to referencing gateways failed template_id={}: {}",
                    templateId, exc.getMessage());
        }
        return Optional.of(withCount(row.get(), referenceCounts()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    /**
     * Deletes a template after checking it is not referenced, removing it from referencing gateways first.
     *
     * @param templateId template id
     * @return true when a row was deleted, false when not found
     */
    public boolean delete(String templateId) {
        Map<String, Object> key = Map.of("template_id", templateId);
        if (handler.get(ReactTemplate.TABLE, key).isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, ReactTemplate.KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, ReactTemplate.KIND, templateId);
        return handler.delete(ReactTemplate.TABLE, key);
    }
}
