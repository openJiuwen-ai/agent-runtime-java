/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.McpTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.McpTemplateListQuery;
import com.openjiuwen.manager.server.schemas.McpTemplateOut;
import com.openjiuwen.manager.server.schemas.McpTemplateUpdateBody;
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
 * Port of manager_server/core/template/mcp_template.py {@code McpTemplateService}.
 *
 * <p>MCP template ({@code mcp_template}) CRUD; updates and deletes are propagated to the gateways whose agent
 * templates reference the MCP template through their {@code mcp} slot.
 *
 * @since 2026-12-18
 */
@Service
public class McpTemplateService {
    private static final String KIND = "mcp_templates";

    private static final int MAX_PAGE_SIZE = 200;

    private final DbHandler handler;

    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param pushTemplateToGateway gateway push helper
     */
    public McpTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    /** Reference count: number of agent templates whose {@code mcp} slot references the template. */
    private Map<String, Integer> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(handler, Set.of(TemplateSlotSchemas.MCP_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(McpTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("mcp_entry", body.mcpEntry());
        row.put("enabled", body.enabled());
        row.put("data", body.data());
        return row;
    }

    /**
     * Creates an MCP template.
     *
     * @param body create body
     * @return the created template
     */
    public McpTemplateOut create(McpTemplateCreateBody body) {
        String templateUuid = Utils.newUuid4();
        Map<String, Object> row = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        Map<String, Object> payload = new LinkedHashMap<>(row);
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(McpTemplate.TABLE, payload);
        return McpTemplate.rowToOut(created);
    }

    /**
     * Reads one MCP template.
     *
     * @param templateId template id
     * @return the template, or empty when unknown
     */
    public Optional<McpTemplateOut> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(McpTemplate.TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Integer> counts = referenceCounts();
        return Optional.of(McpTemplate.rowToOut(
                row.get(), counts.getOrDefault(String.valueOf(row.get().get("template_id")), 0)));
    }

    /**
     * Lists MCP templates with paging (page size clamped to 1..200), filters, sorting and an in-process search
     * fallback.
     *
     * @param query list query
     * @return {@code items}, {@code total}, {@code page}, {@code page_size}
     */
    public Map<String, Object> listTemplates(McpTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), MAX_PAGE_SIZE);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, Integer> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(
                query.sortBy(), query.sortOrder(), McpTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(
                    McpTemplate.TABLE, filters, McpTemplate.LIST_ALL_CAP, 0, orderBy);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (McpTemplate.matchesSearch(r, searchQuery)) {
                    items.add(McpTemplate.outDict(
                            r, referenceCounts.getOrDefault(String.valueOf(r.get("template_id")), 0)));
                }
            }
            int total = items.size();
            int offset = (page - 1) * pageSize;
            int from = Math.min(offset, items.size());
            int to = Math.min(offset + pageSize, items.size());
            List<Map<String, Object>> pageItems = new ArrayList<>(items.subList(from, Math.max(from, to)));
            return pageResult(pageItems, total, page, pageSize);
        }

        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(McpTemplate.TABLE, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(McpTemplate.TABLE, filters);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(McpTemplate.outDict(r, referenceCounts.getOrDefault(String.valueOf(r.get("template_id")), 0)));
        }
        return pageResult(items, total, page, pageSize);
    }

    private static Map<String, Object> pageResult(
            List<Map<String, Object>> items, long total, int page, int pageSize) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    /**
     * Partially updates an MCP template. Disabling a referenced template is refused; the gateways are updated
     * before the database row.
     *
     * @param templateId template id
     * @param body update body; only the fields that were set are applied
     * @return the updated template, or empty when unknown
     * @throws TemplateInUseError when disabling a template that is still referenced
     */
    public Optional<McpTemplateOut> update(String templateId, McpTemplateUpdateBody body) {
        Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());

        if (updates.isEmpty()) {
            Optional<Map<String, Object>> row = handler.get(McpTemplate.TABLE, Map.of("template_id", templateId));
            if (row.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Integer> counts = referenceCounts();
            return Optional.of(McpTemplate.rowToOut(
                    row.get(), counts.getOrDefault(String.valueOf(row.get().get("template_id")), 0)));
        }

        Optional<Map<String, Object>> existing = handler.get(McpTemplate.TABLE, Map.of("template_id", templateId));
        if (existing.isEmpty()) {
            return Optional.empty();
        }

        Object existingEnabled = existing.get().containsKey("enabled") ? existing.get().get("enabled") : Boolean.TRUE;
        if (Boolean.FALSE.equals(updates.get("enabled")) && A2aAccessPolicyTemplate.truthy(existingEnabled)) {
            pushTemplateToGateway.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(
                McpTemplate.TABLE, Map.of("template_id", templateId), payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Integer> counts = referenceCounts();
        return Optional.of(McpTemplate.rowToOut(
                row.get(), counts.getOrDefault(String.valueOf(row.get().get("template_id")), 0)));
    }

    /**
     * Deletes an MCP template after checking that it is deletable and removing it from the referencing gateways.
     *
     * @param templateId template id
     * @return whether a row was deleted ({@code false} when unknown)
     * @throws TemplateInUseError when the template is still referenced
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(McpTemplate.TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(McpTemplate.TABLE, Map.of("template_id", templateId));
    }
}
