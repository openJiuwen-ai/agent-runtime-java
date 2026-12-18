/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.ALLOWED_SORT_FIELDS;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.KIND;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.LIST_ALL_CAP;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.TABLE;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.refCount;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.rowToOut;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.truthy;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateUpdateBody;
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
 * Port of manager_server/core/template/extension_config_template.py {@code ExtensionConfigTemplateService}.
 *
 * <p>CRUD of extension config templates (gateway / agent_server hooks). Updates and deletes are propagated to the
 * gateways that reference the template.
 *
 * @since 2026-12-18
 */
@Service
public class ExtensionConfigTemplateService {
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
    public ExtensionConfigTemplateService(DbHandler handler, PushTemplateToGateway gatewayPush) {
        this(handler, gatewayPush, Clock.systemUTC());
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler database handler
     * @param gatewayPush gateway template push / reference checks
     * @param clock clock for timestamps
     */
    ExtensionConfigTemplateService(DbHandler handler, PushTemplateToGateway gatewayPush, Clock clock) {
        this.handler = handler;
        this.gatewayPush = gatewayPush;
        this.clock = clock;
    }

    /** Reference count: number of agent templates whose extension_config slot references each template. */
    private Map<String, ? extends Number> referenceCounts() {
        return gatewayPush.countAgentTemplateReferenceCounts(handler,
                Set.of(TemplateSlotSchemas.EXTENSION_CONFIG_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(ExtensionConfigTemplateCreateBody body, String templateId) {
        Map<String, Object> hookConfig = ExtensionConfigTemplate.validateHookConfig(body.hookConfig(),
                body.hookType());
        Map<String, Object> customConfig = body.customConfig() != null ? body.customConfig() : new LinkedHashMap<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("component", body.component());
        row.put("hook_type", body.hookType());
        row.put("hook_config", hookConfig);
        row.put("custom_config", customConfig);
        row.put("enabled", body.enabled());
        row.put("data", body.data());
        return row;
    }

    /**
     * Creates a template.
     *
     * @param body create body
     * @return the created template
     */
    public ExtensionConfigTemplateOut create(ExtensionConfigTemplateCreateBody body) {
        String templateUuid = UUID.randomUUID().toString();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        OffsetDateTime now = Utils.utcNow(clock);
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return rowToOut(created);
    }

    /**
     * Reads one template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<ExtensionConfigTemplateOut> get(String templateId) {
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
    public Map<String, Object> listTemplates(ExtensionConfigTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        if (query.component() != null) {
            filters.put("component", query.component());
        }
        if (query.hookType() != null) {
            filters.put("hook_type", query.hookType());
        }

        Map<String, ? extends Number> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, LIST_ALL_CAP, 0, orderBy);
            List<ExtensionConfigTemplateOut> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (ExtensionConfigTemplate.matchesSearch(r, searchQuery)) {
                    items.add(rowToOut(r, refCount(referenceCounts, r.get("template_id"))));
                }
            }
            int total = items.size();
            int offset = (page - 1) * pageSize;
            List<ExtensionConfigTemplateOut> pageItems = items.subList(Math.min(offset, total),
                    Math.min(offset + pageSize, total));
            return pageResult(new ArrayList<>(pageItems), total, page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(TABLE, filters);
        List<ExtensionConfigTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(rowToOut(r, refCount(referenceCounts, r.get("template_id"))));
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
     */
    public Optional<ExtensionConfigTemplateOut> update(String templateId, ExtensionConfigTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a template.
     *
     * @param templateId template id
     * @param fieldsSet the fields the client sent (Python {@code body.model_dump(exclude_unset=True)}), keyed by
     *     wire (snake_case) name
     * @return the updated template or empty when not found
     */
    public Optional<ExtensionConfigTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);

        if (updates.isEmpty()) {
            Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
            if (row.isEmpty()) {
                return Optional.empty();
            }
            Map<String, ? extends Number> counts = referenceCounts();
            return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
        }

        Optional<Map<String, Object>> existingRow = handler.get(TABLE, Map.of("template_id", templateId));
        if (existingRow.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = existingRow.get();

        if (Boolean.FALSE.equals(updates.get("enabled")) && truthy(existing.getOrDefault("enabled", Boolean.TRUE))) {
            gatewayPush.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        Object hookType = updates.containsKey("hook_type")
                ? updates.get("hook_type")
                : existing.getOrDefault("hook_type", "");
        if (updates.get("hook_config") != null) {
            updates.put("hook_config", ExtensionConfigTemplate.validateHookConfig(updates.get("hook_config"),
                    hookType));
        }

        gatewayPush.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow(clock));
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, ? extends Number> counts = referenceCounts();
        return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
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
