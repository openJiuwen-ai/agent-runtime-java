/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.ALLOWED_SORT_FIELDS;
import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.CONTENT_UPDATE_FIELDS;
import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.KIND;
import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.LIST_ALL_CAP;
import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.TABLE;
import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.rowRevision;
import static com.openjiuwen.manager.server.core.template.ExpertPackageTemplate.rowToOut;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.refCount;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.truthy;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateOut;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/template/expert_package_template.py {@code ExpertPackageTemplateService}.
 *
 * <p>CRUD of expert package templates (bundles of hub agent templates / agent groups). Content updates use
 * optimistic locking on the {@code revision} column: the client must send the {@code expected_revision} it opened.
 *
 * @since 2026-12-18
 */
@Service
public class ExpertPackageTemplateService {
    private static final String STALE_MESSAGE = "expert package template was modified by another editor";

    private final DbHandler handler;
    private final PushTemplateToGateway gatewayPush;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param gatewayPush gateway template push / reference checks
     */
    @Autowired
    public ExpertPackageTemplateService(DbHandler handler, PushTemplateToGateway gatewayPush) {
        this(handler, gatewayPush, Clock.systemUTC());
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler database handler
     * @param gatewayPush gateway template push / reference checks
     * @param clock clock for timestamps
     */
    ExpertPackageTemplateService(DbHandler handler, PushTemplateToGateway gatewayPush, Clock clock) {
        this.handler = handler;
        this.gatewayPush = gatewayPush;
        this.clock = clock;
    }

    /** Reference count: number of agent templates whose expert_package slot references each row. */
    private Map<String, ? extends Number> referenceCounts() {
        return gatewayPush.countAgentTemplateReferenceCounts(handler,
                Set.of(TemplateSlotSchemas.EXPERT_PACKAGE_SLOT));
    }

    /**
     * Creates a template.
     *
     * @param body create body
     * @return the created template
     * @throws IllegalArgumentException when a package item is invalid
     */
    public ExpertPackageTemplateOut create(ExpertPackageTemplateCreateBody body) {
        List<Map<String, String>> packages = ExpertPackageTemplate.normalizePackageItems(body.packages());
        OffsetDateTime now = Utils.utcNow(clock);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("template_id", UUID.randomUUID().toString());
        payload.put("template_name", body.templateName());
        payload.put("description", body.description());
        payload.put("packages", packages);
        payload.put("enabled", body.enabled());
        payload.put("revision", 0);
        payload.put("created_at", now);
        payload.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return rowToOut(created);
    }

    /**
     * Reads one template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<ExpertPackageTemplateOut> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, ? extends Number> counts = referenceCounts();
        return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
    }

    /**
     * Lists templates with filters, search, sorting and paging.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(ExpertPackageTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, ? extends Number> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, LIST_ALL_CAP, 0, orderBy);
            List<ExpertPackageTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (ExpertPackageTemplate.matchesSearch(row, searchQuery)) {
                    items.add(rowToOut(row, refCount(referenceCounts, row.get("template_id"))));
                }
            }
            int offset = (page - 1) * pageSize;
            List<ExpertPackageTemplateOut> pageItems = new ArrayList<>(items.subList(Math.min(offset, items.size()),
                    Math.min(offset + pageSize, items.size())));
            return pageResult(pageItems, items.size(), page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(TABLE, filters);
        List<ExpertPackageTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(rowToOut(row, refCount(referenceCounts, row.get("template_id"))));
        }
        return pageResult(items, total, page, pageSize);
    }

    private static Map<String, Object> pageResult(List<?> items, long total, int page, int pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Updates a template from a PATCH body (only the fields the client sent).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when not found
     * @throws ExpertPackageTemplateConflict when the revision check fails
     */
    public Optional<ExpertPackageTemplateOut> update(String templateId, ExpertPackageTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a template with optimistic locking on {@code revision}.
     *
     * @param templateId template id
     * @param fieldsSet the fields the client sent (Python {@code body.model_dump(exclude_unset=True)}), keyed by
     *     wire (snake_case) name; may contain {@code expected_revision}
     * @return the updated template or empty when not found
     * @throws ExpertPackageTemplateConflict when content changes lack expected_revision or the revision is stale
     * @throws IllegalArgumentException when a package item is invalid
     */
    public Optional<ExpertPackageTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);
        Object expectedRaw = updates.remove("expected_revision");
        Optional<Map<String, Object>> existingRow = handler.get(TABLE, Map.of("template_id", templateId));
        if (existingRow.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = existingRow.get();

        boolean contentTouched = false;
        for (String key : updates.keySet()) {
            if (CONTENT_UPDATE_FIELDS.contains(key)) {
                contentTouched = true;
                break;
            }
        }
        boolean expectedProvided = expectedRaw != null;
        if (contentTouched && !expectedProvided) {
            throw new ExpertPackageTemplateConflict(
                    "expert package template content update requires expected_revision");
        }

        int current = rowRevision(existing);
        if (expectedProvided) {
            int expected = toInt(expectedRaw);
            if (expected != current) {
                throw new ExpertPackageTemplateConflict(STALE_MESSAGE);
            }
        }

        if (updates.containsKey("packages")) {
            Object packages = updates.get("packages");
            updates.put("packages", ExpertPackageTemplate.normalizePackageItems(
                    packages == null ? null : asList(packages)));
        }
        if (updates.isEmpty()) {
            Map<String, ? extends Number> counts = referenceCounts();
            return Optional.of(rowToOut(existing, refCount(counts, existing.get("template_id"))));
        }

        if (Boolean.FALSE.equals(updates.get("enabled")) && truthy(existing.getOrDefault("enabled", Boolean.TRUE))) {
            gatewayPush.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("revision", current + 1);
        payload.put("updated_at", Utils.utcNow(clock));

        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("id", existing.get("id"));
        filters.put("revision", current);
        Optional<Map<String, Object>> row = handler.update(TABLE, filters, payload);
        if (row.isEmpty()) {
            Optional<Map<String, Object>> currentRow = handler.get(TABLE, Map.of("template_id", templateId));
            if (currentRow.isEmpty()) {
                return Optional.empty();
            }
            throw new ExpertPackageTemplateConflict(STALE_MESSAGE);
        }

        gatewayPush.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, ? extends Number> counts = referenceCounts();
        return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
    }

    /** Python {@code int(expected_raw)}. */
    private static int toInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid literal for int() with base 10: '" + value + "'", e);
        }
    }

    private static List<?> asList(Object value) {
        if (value instanceof List) {
            return (List<?>) value;
        }
        throw new IllegalArgumentException("packages must be a list");
    }

    /**
     * Deletes a template after checking that it is not referenced, removing it from referencing gateways first.
     *
     * @param templateId template id
     * @return whether a row was deleted
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return false;
        }
        gatewayPush.assertTemplateDeletable(handler, templateId, KIND);
        gatewayPush.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(TABLE, Map.of("template_id", templateId));
    }
}
