/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateListQuery;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateOut;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateUpdateBody;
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
 * Port of manager_server/core/template/embedding_template.py.
 *
 * <p>Business logic of the embedding templates: CRUD, paged listing with in-memory search and
 * the "reference count" (number of agent templates whose embedding_model slot references the template).
 *
 * @since 2026-12-18
 */
@Service
public class EmbeddingTemplateService {
    private final DbHandler handler;
    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param pushTemplateToGateway gateway push and reference-check helpers
     */
    public EmbeddingTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    /** Reference count: number of agent templates whose embedding_model slot references a template of this kind. */
    private Map<String, ? extends Number> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(
                handler, Set.of(TemplateSlotSchemas.EMBEDDING_MODEL_SLOT));
    }

    /**
     * Creates an embedding template.
     *
     * @param body create body
     * @return created template
     */
    public EmbeddingTemplateOut create(EmbeddingTemplateCreateBody body) {
        Object now = Utils.utcNow();
        // Same keys and order as Python body.model_dump(), then the generated id and timestamps.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("template_name", body.templateName());
        payload.put("description", body.description());
        payload.put("api_base", body.apiBase());
        payload.put("api_key", body.apiKey());
        payload.put("model_id", body.modelId());
        payload.put("model_provider", body.modelProvider());
        payload.put("parameters", body.parameters());
        payload.put("client_config", body.clientConfig());
        payload.put("enabled", body.enabled());
        payload.put("data", body.data());
        payload.put("template_id", Utils.newUuid4());
        payload.put("created_at", now);
        payload.put("updated_at", now);
        Map<String, Object> created = handler.create(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, payload);
        return EmbeddingTemplate.rowToOut(created);
    }

    /**
     * Gets a template by id.
     *
     * @param templateId template id
     * @return template, empty when not found
     */
    public Optional<EmbeddingTemplateOut> get(String templateId) {
        Map<String, Object> key = Map.of("template_id", templateId);
        Optional<Map<String, Object>> row = handler.get(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, key);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withCount(row.get(), referenceCounts()));
    }

    private static EmbeddingTemplateOut withCount(Map<String, Object> row, Map<String, ? extends Number> counts) {
        return EmbeddingTemplate.rowToOut(row, EmbeddingTemplate.refCount(counts, row.get("template_id")));
    }

    /**
     * Lists templates with paging, optional enabled / model_provider filters, free-text search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(EmbeddingTemplateListQuery query) {
        int page = Math.max(EmbeddingTemplate.intValue(query.page(), 1), 1);
        int pageSize = Math.min(Math.max(EmbeddingTemplate.intValue(query.pageSize(), 20), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        String providerQuery = query.modelProvider() == null ? "" : query.modelProvider().strip();
        if (!providerQuery.isEmpty()) {
            filters.put("model_provider", providerQuery);
        }

        Map<String, ? extends Number> counts = referenceCounts();
        var orderBy = Common.resolveOrderBy(
                query.sortBy(), query.sortOrder(), EmbeddingTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(
                    EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, filters, EmbeddingTemplate.LIST_ALL_CAP, 0, orderBy);
            List<EmbeddingTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (EmbeddingTemplate.matchesSearch(r, searchQuery)) {
                    items.add(withCount(r, counts));
                }
            }
            int offset = (page - 1) * pageSize;
            return EmbeddingTemplate.pageResult(
                    EmbeddingTemplate.slice(items, offset, pageSize), items.size(), page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(
                EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, filters);
        List<EmbeddingTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(withCount(r, counts));
        }
        return EmbeddingTemplate.pageResult(items, total, page, pageSize);
    }

    /**
     * Partially updates a template; only fields explicitly present in the request are written. Disabling a template
     * that is still referenced is rejected. Referencing gateways are patched before the DB write.
     *
     * @param templateId template id
     * @param body update body
     * @return updated template, empty when not found
     */
    public Optional<EmbeddingTemplateOut> update(String templateId, EmbeddingTemplateUpdateBody body) {
        Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());
        Map<String, Object> key = Map.of("template_id", templateId);
        Optional<Map<String, Object>> existing = handler.get(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, key);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        if (updates.isEmpty()) {
            return Optional.of(withCount(existing.get(), referenceCounts()));
        }
        if (Boolean.FALSE.equals(updates.get("enabled"))
                && EmbeddingTemplate.truthy(existing.get(), "enabled", true)) {
            pushTemplateToGateway.assertTemplateNotReferenced(
                    handler, templateId, EmbeddingTemplate.KIND, "disable");
        }

        pushTemplateToGateway.updateTemplateOnReferencingGateways(
                handler, EmbeddingTemplate.KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, key, payload);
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
        if (handler.get(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, key).isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, EmbeddingTemplate.KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, EmbeddingTemplate.KIND, templateId);
        return handler.delete(EmbeddingTemplate.EMBEDDING_TEMPLATE_TABLE, key);
    }
}
