/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.manager.server.core.template.CompressorModelResolver;
import com.openjiuwen.manager.server.infrastructure.PyStrings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/import_export/standalone.py {@code ReactTemplateAdapter}.
 *
 * <p>React catalog adapter: the export carries the {@code model_template} rows referenced by the React body so
 * that model references are not left dangling after an import.
 *
 * @since 2026-12-18
 */
public class ReactTemplateAdapter extends CatalogAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(ReactTemplateAdapter.class);

    /**
     * Creates the adapter.
     *
     * @param module standalone module helpers
     */
    public ReactTemplateAdapter(Standalone module) {
        super(new CatalogKind("react", "react_template", "ReactTemplate",
                List.of("model_template", "react_template")), module);
    }

    /**
     * Exports React templates together with the model templates they reference.
     *
     * @param context import/export context
     * @param resourceIds React template ids
     * @return the workbook
     */
    @Override
    public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        List<Map<String, Object>> reactRows = module().rowsByIds(context.handler(), "react_template", resourceIds);
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("react_template", reactRows);
        Set<String> modelIds = new TreeSet<>(PyStrings.CODE_POINT_ORDER);
        for (Map<String, Object> reactRow : reactRows) {
            Object data = reactRow.get("data");
            if (!(data instanceof Map<?, ?> body)) {
                // Malformed data (not a dict) carries no extractable model references; log it so the missing
                // model rows are not skipped silently.
                LOG.warn("[export] react template {} data is not a dict; skip model collection",
                        reactRow.get("template_id"));
                continue;
            }
            modelIds.addAll(CompressorModelResolver.extractReactModelTemplateIds(castBody(body)));
        }
        if (!modelIds.isEmpty()) {
            List<Map<String, Object>> values = new ArrayList<>();
            for (String modelId : modelIds) {
                Optional<Map<String, Object>> row =
                        context.handler().get("model_template", Map.of("template_id", modelId));
                row.ifPresent(found -> values.add(
                        Cluster.rowDict(found, Cluster.DEF_BY_TABLE.get("model_template"))));
            }
            rows.put("model_template", values);
        }
        return module().managerWorkbook(resourceType(), resourceIds, kind().label(), rows, kind().allowedTables());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> castBody(Map<?, ?> body) {
        return (Map<String, Object>) body;
    }
}
