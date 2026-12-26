/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Port of manager_server/core/import_export/standalone.py {@code CatalogAdapter}.
 *
 * <p>Import/export adapter for one standalone catalog kind: exports the selected primary rows, preflights a
 * workbook against the database and creates the missing rows as a snapshot.
 *
 * @since 2026-12-18
 */
public class CatalogAdapter implements ImportExportAdapter {
    private final CatalogKind kind;

    private final String resourceType;

    private final Standalone module;

    /**
     * Creates the adapter.
     *
     * @param kind catalog kind
     * @param module standalone module helpers
     */
    public CatalogAdapter(CatalogKind kind, Standalone module) {
        this.kind = kind;
        this.resourceType = kind.resourceType();
        this.module = module;
    }

    /**
     * Returns the catalog kind.
     *
     * @return the kind
     */
    public CatalogKind kind() {
        return kind;
    }

    /**
     * Returns the import/export resource type key.
     *
     * @return the resource type
     */
    @Override
    public String resourceType() {
        return resourceType;
    }

    /**
     * Returns the standalone module helpers.
     *
     * @return the module bean
     */
    protected Standalone module() {
        return module;
    }

    /**
     * Exports one resource.
     *
     * @param context import/export context
     * @param resourceId business id
     * @return the workbook
     */
    @Override
    public WorkbookData export(ImportExportContext context, String resourceId) {
        return exportMany(context, List.of(resourceId));
    }

    private void checkSourceKind(List<Map<String, Object>> rows) {
        String sourceKind = kind.sourceKind();
        if (sourceKind != null && !sourceKind.isEmpty()
                && rows.stream().anyMatch(row -> !Objects.equals(row.get("kind"), sourceKind))) {
            throw new IllegalArgumentException("workbook can only contain " + sourceKind + " source configurations");
        }
    }

    /**
     * Declares that this adapter exports several resources into one workbook.
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsExportMany() {
        return true;
    }

    /**
     * Exports several resources into one workbook.
     *
     * @param context import/export context
     * @param resourceIds business ids
     * @return the workbook
     */
    @Override
    public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        List<Map<String, Object>> rows = module.rowsByIds(context.handler(), kind.primaryTable(), resourceIds);
        checkSourceKind(rows);
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        rowsByTable.put(kind.primaryTable(), rows);
        return module.managerWorkbook(resourceType, resourceIds, kind.label(), rowsByTable, kind.allowedTables());
    }

    private Map<String, List<Map<String, Object>>> decode(WorkbookData workbook) {
        return Standalone.decodeManagerWorkbook(workbook, kind.primaryTable(), kind.allowedTables());
    }

    /**
     * Validates a workbook against the database without writing.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return the preflight report
     */
    @Override
    public Map<String, Object> preflight(ImportExportContext context, WorkbookData workbook) {
        Map<String, List<Map<String, Object>>> rows = decode(workbook);
        List<Map<String, Object>> actions =
                new ArrayList<>(Standalone.catalogStructuralActions(rows, kind.primaryTable()));
        actions.addAll(ClusterPart2.validateImportRows(rows));
        checkSourceKind(rows.getOrDefault(kind.primaryTable(), List.of()));
        actions.addAll(module.clusterPart2().managerActions(context.handler(), rows));
        actions.addAll(module.clusterPart2().dependencyActions(context.handler(), rows));
        actions.addAll(module.a2aPolicyDependencyActions(context.handler(), rows));
        return Standalone.report(resourceType, workbook.resourceId(), actions);
    }

    /**
     * Imports a workbook after a successful preflight.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return the apply result
     * @throws IllegalArgumentException when the preflight reports blocking issues
     */
    @Override
    public Map<String, Object> apply(ImportExportContext context, WorkbookData workbook) {
        Map<String, List<Map<String, Object>>> rows = decode(workbook);
        Map<String, Object> report = preflight(context, workbook);
        Standalone.requireImportable(report);
        ClusterPart2.validateImportRows(rows);
        int created = new StandaloneCatalogImportService(context.handler()).createMissing(rows);
        return Standalone.applyResult(resourceType, workbook.resourceId(), created, List.of(), report);
    }
}
