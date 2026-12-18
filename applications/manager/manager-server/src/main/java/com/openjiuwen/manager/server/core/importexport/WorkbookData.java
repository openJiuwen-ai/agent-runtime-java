/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/core/import_export/registry.py.
 *
 * <p>A whole import/export workbook (Python dataclass {@code WorkbookData}).
 *
 * @param resourceType adapter resource type, e.g. {@code cluster}
 * @param resourceId exported resource id
 * @param resourceName exported resource display name
 * @param sheets worksheets in order
 * @param formatVersion workbook format version (default {@code 1.0})
 * @param metadata free-form metadata (default empty, mutable)
 */
public record WorkbookData(
        String resourceType,
        String resourceId,
        String resourceName,
        List<SheetData> sheets,
        String formatVersion,
        Map<String, Object> metadata) {

    /** Python default of {@code format_version}. */
    public static final String DEFAULT_FORMAT_VERSION = "1.0";

    /**
     * Canonical constructor; replaces {@code null} values with the Python defaults.
     */
    public WorkbookData {
        sheets = sheets == null ? new ArrayList<>() : sheets;
        formatVersion = formatVersion == null ? DEFAULT_FORMAT_VERSION : formatVersion;
        metadata = metadata == null ? new LinkedHashMap<>() : metadata;
    }

    /**
     * Workbook with the default format version and empty metadata.
     *
     * @param resourceType resource type
     * @param resourceId resource id
     * @param resourceName resource name
     * @param sheets sheets
     */
    public WorkbookData(String resourceType, String resourceId, String resourceName, List<SheetData> sheets) {
        this(resourceType, resourceId, resourceName, sheets, DEFAULT_FORMAT_VERSION, new LinkedHashMap<>());
    }

    /**
     * Workbook with empty metadata.
     *
     * @param resourceType resource type
     * @param resourceId resource id
     * @param resourceName resource name
     * @param sheets sheets
     * @param formatVersion format version
     */
    public WorkbookData(String resourceType, String resourceId, String resourceName, List<SheetData> sheets,
            String formatVersion) {
        this(resourceType, resourceId, resourceName, sheets, formatVersion, new LinkedHashMap<>());
    }
}
