/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateUpdateBody;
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
 * Port of manager_server/core/template/source_config_template.py ({@code SourceConfigTemplateService}).
 *
 * <p>CRUD business logic of source config templates, including the plaza display name uniqueness rule among
 * enabled templates of the same kind.
 *
 * @since 2026-12-18
 */
@Service
public class SourceConfigTemplateService {
    private static final String TABLE = SourceConfigTemplate.TABLE;

    private static final String KIND = SourceConfigTemplate.KIND;

    private final DbHandler handler;

    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param pushTemplateToGateway gateway template synchronisation
     */
    public SourceConfigTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    private Map<String, Integer> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(handler,
                Set.of(TemplateSlotSchemas.SOURCE_CONFIG_SLOT));
    }

    /**
     * Among enabled templates of the same kind, the effective plaza display name must be unique
     * (Python module function {@code _assert_plaza_display_name_unique}).
     *
     * @param kind template kind
     * @param sourceEntry source entry of the template being written
     * @param enabled whether the template being written is enabled
     * @param excludeTemplateId template id to skip (the template being updated), may be null
     * @throws IllegalArgumentException on a conflict (Python {@code ValueError})
     */
    private void assertPlazaDisplayNameUnique(String kind, Object sourceEntry, boolean enabled,
            String excludeTemplateId) {
        if (!enabled) {
            return;
        }
        String displayName = SourceConfigTemplate.effectivePlazaDisplayName(sourceEntry, kind);
        String needle = SourceConfigTemplate.displayNameKey(displayName);
        if (needle.isEmpty()) {
            return;
        }

        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("kind", kind);
        filters.put("enabled", true);
        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, SourceConfigTemplate.LIST_ALL_CAP, 0);
        String exclude = excludeTemplateId == null ? "" : excludeTemplateId.strip();
        for (Map<String, Object> row : rows) {
            String otherId = SourceConfigTemplate.pyStrOrEmpty(row.get("template_id"));
            if (!exclude.isEmpty() && otherId.equals(exclude)) {
                continue;
            }
            Object otherEntry = row.get("source_entry");
            String otherName = SourceConfigTemplate.effectivePlazaDisplayName(otherEntry, kind);
            if (!SourceConfigTemplate.displayNameKey(otherName).equals(needle)) {
                continue;
            }
            String otherSourceId = "";
            if (otherEntry instanceof Map<?, ?> entry) {
                otherSourceId = SourceConfigTemplate.pyStrOrEmpty(entry.get("source_id")).strip();
            }
            String otherTemplateName = SourceConfigTemplate.pyStrOrEmpty(row.get("template_name")).strip();
            throw new IllegalArgumentException(
                    "plaza display name conflicts with an enabled source config template "
                            + "of the same kind: display_name=" + SourceConfigTemplate.pyRepr(displayName)
                            + ", conflict_template="
                            + SourceConfigTemplate.pyRepr(otherTemplateName.isEmpty() ? otherId : otherTemplateName)
                            + ", conflict_source_id=" + (otherSourceId.isEmpty() ? "\u2014" : otherSourceId));
        }
    }

    private static Map<String, Object> buildRowForCreate(SourceConfigTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("kind", body.kind());
        row.put("source_entry", body.sourceEntry());
        row.put("enabled", body.enabled());
        row.put("data", body.data());
        return row;
    }

    /**
     * Creates a source config template.
     *
     * @param body create body
     * @return created template
     * @throws IllegalArgumentException when the display name is missing or conflicts
     */
    public SourceConfigTemplateOut create(SourceConfigTemplateCreateBody body) {
        SourceConfigTemplate.assertExplicitDisplayName(body.sourceEntry());
        assertPlazaDisplayNameUnique(body.kind(), body.sourceEntry(), SourceConfigTemplate.truthy(body.enabled()),
                null);
        String templateUuid = Utils.newUuid4();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return SourceConfigTemplate.rowToOut(created);
    }

    /**
     * Reads one source config template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<SourceConfigTemplateOut> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withReferenceCount(row.get()));
    }

    private SourceConfigTemplateOut withReferenceCount(Map<String, Object> row) {
        Map<String, Integer> counts = referenceCounts();
        return SourceConfigTemplate.rowToOut(row, counts.getOrDefault(String.valueOf(row.get("template_id")), 0));
    }

    /**
     * Lists source config templates with pagination, filters, search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(SourceConfigTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        if (query.kind() != null && !query.kind().isEmpty()) {
            filters.put("kind", query.kind());
        }

        Map<String, Integer> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                SourceConfigTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        int offset = (page - 1) * pageSize;
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, SourceConfigTemplate.LIST_ALL_CAP, 0,
                    orderBy);
            List<SourceConfigTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (SourceConfigTemplate.matchesSearch(r, searchQuery)) {
                    items.add(SourceConfigTemplate.rowToOut(r,
                            referenceCounts.getOrDefault(String.valueOf(r.get("template_id")), 0)));
                }
            }
            int total = items.size();
            List<SourceConfigTemplateOut> pageItems = items.subList(Math.min(offset, total),
                    Math.min(offset + pageSize, total));
            return pageResult(new ArrayList<>(pageItems), total, page, pageSize);
        }

        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(TABLE, filters);
        List<SourceConfigTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(SourceConfigTemplate.rowToOut(r,
                    referenceCounts.getOrDefault(String.valueOf(r.get("template_id")), 0)));
        }
        return pageResult(items, total, page, pageSize);
    }

    private static Map<String, Object> pageResult(List<SourceConfigTemplateOut> items, long total, int page,
            int pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Updates a source config template from a request body (only the fields set in the request).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when it does not exist
     */
    public Optional<SourceConfigTemplateOut> update(String templateId, SourceConfigTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a source config template (Python {@code body.model_dump(exclude_unset=True)} already applied).
     *
     * @param templateId template id
     * @param fieldsSet fields explicitly set in the request (explicit nulls kept)
     * @return the updated template or empty when it does not exist
     * @throws IllegalArgumentException when the display name is missing or conflicts
     */
    public Optional<SourceConfigTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);

        if (updates.isEmpty()) {
            return get(templateId);
        }

        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = found.get();
        boolean existingEnabled = !existing.containsKey("enabled")
                || SourceConfigTemplate.truthy(existing.get("enabled"));

        if (Boolean.FALSE.equals(updates.get("enabled")) && existingEnabled) {
            pushTemplateToGateway.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        Object kindValue = updates.containsKey("kind") ? updates.get("kind") : existing.getOrDefault("kind", "");
        String mergedKind = SourceConfigTemplate.pyStrOrEmpty(kindValue);
        Object mergedEntry = updates.containsKey("source_entry") ? updates.get("source_entry")
                : existing.get("source_entry");
        boolean mergedEnabled;
        if (updates.containsKey("enabled")) {
            mergedEnabled = SourceConfigTemplate.truthy(updates.get("enabled"));
        } else {
            mergedEnabled = existingEnabled;
        }
        // Form saves carry source_entry; enabling legacy data also requires display_name to be filled in.
        if (updates.containsKey("source_entry") || Boolean.TRUE.equals(updates.get("enabled"))) {
            SourceConfigTemplate.assertExplicitDisplayName(mergedEntry);
        }
        assertPlazaDisplayNameUnique(mergedKind, mergedEntry, mergedEnabled, templateId);

        pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withReferenceCount(row.get()));
    }

    /**
     * Deletes a source config template after the reference check and the gateway delete.
     *
     * @param templateId template id
     * @return whether the template existed and was deleted
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(TABLE, Map.of("template_id", templateId));
    }
}
