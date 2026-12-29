/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/core/import_export/registry.py.
 *
 * <p>Import/export adapter of one resource type (Python {@code Protocol ImportExportAdapter}).
 * Error contract used by the router: {@link IdentityServiceUnavailableError} → 503,
 * {@link java.util.NoSuchElementException} (Python {@code LookupError}) → 404,
 * {@link IllegalArgumentException} (Python {@code ValueError}) → 400.
 */
public interface ImportExportAdapter {

    /**
     * Resource type key, e.g. {@code cluster} (Python attribute {@code resource_type}).
     *
     * @return resource type
     */
    String resourceType();

    /**
     * Exports one resource to a workbook.
     *
     * @param context request context
     * @param resourceId resource id
     * @return workbook
     */
    WorkbookData export(ImportExportContext context, String resourceId);

    /**
     * Dry-runs an import and returns the action report.
     *
     * @param context request context
     * @param workbook decoded workbook
     * @return preflight report
     */
    Map<String, Object> preflight(ImportExportContext context, WorkbookData workbook);

    /**
     * Applies an import.
     *
     * @param context request context
     * @param workbook decoded workbook
     * @return apply result
     */
    Map<String, Object> apply(ImportExportContext context, WorkbookData workbook);

    /**
     * Whether the adapter implements {@link #exportMany} (Python: the adapter has an
     * {@code export_many} attribute; the router checks it with {@code getattr}).
     *
     * @return true when several resources can be exported into one workbook
     */
    default boolean supportsExportMany() {
        return false;
    }

    /**
     * Exports several resources into one workbook (optional Python {@code export_many}).
     *
     * @param context request context
     * @param resourceIds resource ids
     * @return workbook
     */
    default WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        throw new UnsupportedOperationException(resourceType() + " does not support export_many");
    }
}
