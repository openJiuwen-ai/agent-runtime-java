/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.ModelTemplateConnectionTestBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateConnectionTestOut;
import com.openjiuwen.manager.server.schemas.ModelTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ModelTemplateOut;
import com.openjiuwen.manager.server.schemas.ModelTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Port of manager_server/core/template/model_template.py ({@code ModelTemplateService}).
 *
 * <p>CRUD business logic of model templates, reference counting (agent template model slots plus react
 * template compressors), react template re-push after resolver-relevant changes, and connection probing.
 *
 * @since 2026-12-18
 */
@Service
public class ModelTemplateService {
    private static final String TABLE = ModelTemplate.TABLE;

    private static final String KIND = ModelTemplate.KIND;

    private final DbHandler handler;

    private final PushTemplateToGateway pushTemplateToGateway;

    private final ModelTemplateConnectivity modelTemplateConnectivity;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param pushTemplateToGateway gateway template synchronisation
     * @param modelTemplateConnectivity model connection probe
     */
    public ModelTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway,
            ModelTemplateConnectivity modelTemplateConnectivity) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
        this.modelTemplateConnectivity = modelTemplateConnectivity;
    }

    /**
     * Reference counts: agent template model slot references plus react template compressor references (the same
     * source as the delete protection).
     */
    private Map<String, Integer> referenceCounts() {
        Map<String, Integer> counts = new HashMap<>(pushTemplateToGateway.countAgentTemplateReferenceCounts(handler,
                TemplateSlotSchemas.MODEL_TEMPLATE_SLOTS));
        for (Map.Entry<String, Integer> entry : CompressorModelResolver.countReactModelReferenceCounts(handler)
                .entrySet()) {
            counts.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }
        return counts;
    }

    private static Map<String, Object> buildRowForCreate(ModelTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("model_type", body.modelType());
        row.put("api_base", body.apiBase());
        row.put("api_key", body.apiKey());
        row.put("model_id", body.modelId());
        row.put("model_provider", body.modelProvider());
        row.put("parameters", body.parameters());
        row.put("timeout", body.timeout());
        row.put("retry_count", ModelTemplate.MODEL_TEMPLATE_STORED_RETRY_COUNT);
        row.put("verify_ssl", body.verifySsl());
        row.put("enabled", body.enabled());
        row.put("data", body.data());
        return row;
    }

    /**
     * Creates a model template.
     *
     * @param body create body
     * @return created template
     * @throws ModelTemplateNameDuplicated when the database-level unique name index rejects the row
     */
    public ModelTemplateOut create(ModelTemplateCreateBody body) {
        String templateUuid = Utils.newUuid4();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created;
        try {
            created = handler.create(TABLE, payload);
        } catch (DataIntegrityViolationException exc) {
            // Database-level unique index (MariaDB *_ci / PostgreSQL LOWER) name collision -> 409.
            throw new ModelTemplateNameDuplicated(body.templateName(), exc);
        }
        return ModelTemplate.rowToOut(created);
    }

    /**
     * Reads one model template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<ModelTemplateOut> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withReferenceCount(row.get()));
    }

    private ModelTemplateOut withReferenceCount(Map<String, Object> row) {
        Map<String, Integer> counts = referenceCounts();
        return ModelTemplate.rowToOut(row, counts.getOrDefault(String.valueOf(row.get("template_id")), 0));
    }

    /**
     * Lists model templates with pagination, filters, model type filter, search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(ModelTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        String providerQuery = query.modelProvider() == null ? "" : query.modelProvider().strip();
        if (!providerQuery.isEmpty()) {
            filters.put("model_provider", providerQuery);
        }
        String modelType = Objects.toString(query.modelType(), "");

        Map<String, Integer> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                ModelTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        int offset = (page - 1) * pageSize;
        if (!searchQuery.isEmpty() || !modelType.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, ModelTemplate.LIST_ALL_CAP, 0,
                    orderBy);
            List<ModelTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (!modelType.isEmpty() && !ModelTemplate.rowModelTypes(row).contains(modelType)) {
                    continue;
                }
                if (!searchQuery.isEmpty() && !ModelTemplate.matchesSearch(row, searchQuery)) {
                    continue;
                }
                items.add(ModelTemplate.rowToOut(row,
                        referenceCounts.getOrDefault(String.valueOf(row.get("template_id")), 0)));
            }
            int total = items.size();
            List<ModelTemplateOut> pageItems = new ArrayList<>(items.subList(Math.min(offset, total),
                    Math.min(offset + pageSize, total)));
            return pageResult(pageItems, total, page, pageSize);
        }

        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(TABLE, filters);
        List<ModelTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(ModelTemplate.rowToOut(row,
                    referenceCounts.getOrDefault(String.valueOf(row.get("template_id")), 0)));
        }
        return pageResult(items, total, page, pageSize);
    }

    private static Map<String, Object> pageResult(List<ModelTemplateOut> items, long total, int page,
            int pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Updates a model template from a request body (only the fields set in the request).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when it does not exist
     */
    public Optional<ModelTemplateOut> update(String templateId, ModelTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a model template (Python {@code body.model_dump(exclude_unset=True)} already applied).
     *
     * @param templateId template id
     * @param fieldsSet fields explicitly set in the request (explicit nulls kept)
     * @return the updated template or empty when it does not exist
     * @throws ModelTemplateNameDuplicated when the database-level unique name index rejects the new name
     */
    public Optional<ModelTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);

        if (updates.isEmpty()) {
            return get(templateId);
        }

        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = found.get();
        boolean existingEnabled = !existing.containsKey("enabled") || A2uiTemplate.truthy(existing.get("enabled"));
        if (Boolean.FALSE.equals(updates.get("enabled")) && existingEnabled) {
            pushTemplateToGateway.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row;
        try {
            row = handler.update(TABLE, Map.of("template_id", templateId), payload);
        } catch (DataIntegrityViolationException exc) {
            throw new ModelTemplateNameDuplicated(SourceConfigTemplate.pyStrOrEmpty(payload.get("template_name")),
                    exc);
        }
        if (row.isEmpty()) {
            return Optional.empty();
        }
        // Re-push react templates referencing this model only after the model change is persisted, so the
        // resolver reads the latest model config (the gateway must not inline a stale config). Only fields that
        // affect model resolution trigger it; resync logs failures itself and never blocks this update.
        boolean resolverRelevant = false;
        for (String key : updates.keySet()) {
            if (ModelTemplate.RESOLVER_RELEVANT_FIELDS.contains(key)) {
                resolverRelevant = true;
                break;
            }
        }
        if (resolverRelevant) {
            pushTemplateToGateway.resyncReactTemplatesReferencingModel(handler, templateId);
        }
        return Optional.of(withReferenceCount(row.get()));
    }

    /**
     * Deletes a model template unless react templates or agent templates still reference it.
     *
     * @param templateId template id
     * @return whether the template existed and was deleted
     * @throws IllegalArgumentException when react templates reference the model (Python {@code ValueError})
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return false;
        }
        int reactRefs = CompressorModelResolver.countReactModelReferences(handler, templateId);
        if (reactRefs > 0) {
            throw new IllegalArgumentException(
                    "cannot delete model template: referenced by " + reactRefs + " react template(s)");
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(TABLE, Map.of("template_id", templateId));
    }

    /**
     * Probes the connectivity of an unsaved draft (the "test connection" button of the dialog).
     *
     * @param body draft connection parameters
     * @return probe result
     */
    public ModelTemplateConnectionTestOut testConnectionDraft(ModelTemplateConnectionTestBody body) {
        Map<String, Object> result = modelTemplateConnectivity.probeModelTemplateConnection(
                Objects.toString(body.apiBase(), null),
                body.apiKey(),
                body.modelId(),
                body.modelProvider(),
                body.timeout(),
                SourceConfigTemplate.truthy(body.verifySsl()),
                body.data());
        return ModelTemplate.toConnectionTestOut(result);
    }

    /**
     * Probes the connectivity of a stored model template.
     *
     * @param templateId template id
     * @return probe result or empty when the template does not exist
     */
    @SuppressWarnings("unchecked")
    public Optional<ModelTemplateConnectionTestOut> testConnection(String templateId) {
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = found.get();
        Integer timeout = row.get("timeout") instanceof Number n ? Integer.valueOf(n.intValue()) : null;
        Map<String, Object> data = row.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        Map<String, Object> result = modelTemplateConnectivity.probeModelTemplateConnection(
                SourceConfigTemplate.pyStrOrEmpty(row.get("api_base")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("api_key")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("model_id")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("model_provider")),
                timeout,
                SourceConfigTemplate.truthy(row.get("verify_ssl")),
                data);
        return Optional.of(ModelTemplate.toConnectionTestOut(result));
    }
}
