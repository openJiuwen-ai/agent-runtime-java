/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.manager.server.core.template.CompressorModelResolver;
import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.manager.server.infrastructure.PyStrings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/import_export/standalone.py {@code AgentTemplateAdapter}.
 *
 * <p>Agent template adapter: the export carries every template referenced by the Agent template slots, the model
 * templates referenced by React and recommendation templates, and the outbound A2A agents of the referenced
 * access policies (all of them for denylist policies).
 *
 * @since 2026-12-18
 */
public class AgentTemplateAdapter extends CatalogAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(AgentTemplateAdapter.class);

    /**
     * Creates the adapter.
     *
     * @param module standalone module helpers
     */
    public AgentTemplateAdapter(Standalone module) {
        super(new CatalogKind("agent-template", "agent_template", "AgentTemplate", allowedTables()), module);
    }

    private static List<String> allowedTables() {
        List<String> tables = new ArrayList<>(Standalone.AGENT_DEP_TABLES);
        tables.add("agent_template");
        return tables;
    }

    /**
     * Exports Agent templates together with their referenced templates.
     *
     * @param context import/export context
     * @param resourceIds Agent template ids
     * @return the workbook
     */
    @Override
    public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        List<Map<String, Object>> agentRows = module().rowsByIds(context.handler(), "agent_template", resourceIds);
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("agent_template", agentRows);
        Map<String, Set<String>> wanted = new LinkedHashMap<>();
        for (Map<String, Object> agent : agentRows) {
            for (Map.Entry<String, String> pair
                    : PushTemplateToGateway.slotTemplatePairsFromTemplateRef(agent.get("template_ref"))) {
                String table = Cluster.SLOT_TABLE.get(pair.getKey());
                if (table != null && !table.isEmpty()) {
                    wanted.computeIfAbsent(table, key -> new TreeSet<>(PyStrings.CODE_POINT_ORDER))
                            .add(pair.getValue());
                }
            }
        }
        for (Map.Entry<String, Set<String>> entry : wanted.entrySet()) {
            String table = entry.getKey();
            String key = "a2a_access_policy_template".equals(table) ? "policy_id" : "template_id";
            List<Map<String, Object>> values = new ArrayList<>();
            for (String itemId : entry.getValue()) {
                Optional<Map<String, Object>> row = context.handler().get(table, Map.of(key, itemId));
                row.ifPresent(found -> values.add(Cluster.rowDict(found, Cluster.DEF_BY_TABLE.get(table))));
            }
            rows.put(table, values);
        }

        // React and recommendation templates reference model_template again; collect those second-level
        // model rows as well.
        Set<String> extraModelIds = new HashSet<>();
        for (Map<String, Object> reactRow : rows.getOrDefault("react_template", List.of())) {
            Object data = reactRow.get("data");
            if (!(data instanceof Map<?, ?> body)) {
                // Malformed data (not a dict) carries no extractable model references; log it so the missing
                // model rows are not skipped silently.
                LOG.warn("[export] react template {} data is not a dict; skip model collection",
                        reactRow.get("template_id"));
                continue;
            }
            extraModelIds.addAll(
                    CompressorModelResolver.extractReactModelTemplateIds(ReactTemplateAdapter.castBody(body)));
        }
        for (Map<String, Object> recRow : rows.getOrDefault("recommendation_template", List.of())) {
            String modelId = Standalone.strOrEmpty(recRow.get("model")).strip();
            if (!modelId.isEmpty()) {
                extraModelIds.add(modelId);
            }
        }
        if (!extraModelIds.isEmpty()) {
            List<Map<String, Object>> modelRows = rows.computeIfAbsent("model_template", key -> new ArrayList<>());
            Set<String> existing = new HashSet<>();
            for (Map<String, Object> row : modelRows) {
                existing.add(Standalone.strOrEmpty(row.get("template_id")));
            }
            Set<String> missing = new TreeSet<>(PyStrings.CODE_POINT_ORDER);
            missing.addAll(extraModelIds);
            missing.removeAll(existing);
            for (String modelId : missing) {
                context.handler().get("model_template", Map.of("template_id", modelId)).ifPresent(found ->
                        modelRows.add(Cluster.rowDict(found, Cluster.DEF_BY_TABLE.get("model_template"))));
            }
        }

        List<Map<String, Object>> policies = rows.getOrDefault("a2a_access_policy_template", List.of());
        if (!policies.isEmpty()) {
            rows.put("a2a_outbound_template", outboundAgents(context, policies));
        }

        return module().managerWorkbook(resourceType(), resourceIds, kind().label(), rows, kind().allowedTables());
    }

    private List<Map<String, Object>> outboundAgents(ImportExportContext context,
            List<Map<String, Object>> policies) {
        Set<String> memberIds = new TreeSet<>(PyStrings.CODE_POINT_ORDER);
        boolean includeAll = false;
        for (Map<String, Object> policy : policies) {
            for (Object item : Standalone.listOrEmpty(policy.get("member_template_ids"))) {
                memberIds.add(Standalone.pyStr(item));
            }
            includeAll = includeAll || "denylist".equals(Standalone.strOrEmpty(policy.get("mode")));
        }
        List<Map<String, Object>> outbound = new ArrayList<>();
        if (includeAll) {
            for (Map<String, Object> item : module().cluster().list(context.handler(), "a2a_outbound_template",
                    Map.of())) {
                outbound.add(Cluster.rowDict(item, Cluster.DEF_BY_TABLE.get("a2a_outbound_template")));
            }
        } else {
            for (String itemId : memberIds) {
                context.handler().get("a2a_outbound_template", Map.of("template_id", itemId)).ifPresent(found ->
                        outbound.add(Cluster.rowDict(found, Cluster.DEF_BY_TABLE.get("a2a_outbound_template"))));
            }
        }
        return outbound;
    }
}
