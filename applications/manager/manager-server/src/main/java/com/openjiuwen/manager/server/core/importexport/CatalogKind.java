/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.List;

/**
 * Port of manager_server/core/import_export/standalone.py {@code CatalogKind}.
 *
 * <p>Describes one standalone catalog resource type: the workbook resource type, the primary table, the workbook
 * label and the tables a workbook of this kind may contain. {@code sourceKind} restricts
 * {@code source_config_template} rows to one {@code kind} value; {@code null} means no restriction.
 *
 * @param resourceType import/export resource type key (for example {@code model})
 * @param primaryTable primary table name
 * @param label workbook resource name label
 * @param allowedTables tables that may appear in the workbook
 * @param sourceKind required {@code kind} of source configuration rows, or {@code null}
 * @since 2026-12-18
 */
public record CatalogKind(
        String resourceType, String primaryTable, String label, List<String> allowedTables, String sourceKind) {

    /**
     * Canonical constructor; copies the table list.
     */
    public CatalogKind {
        allowedTables = List.copyOf(allowedTables);
    }

    /**
     * Creates a kind without a source-kind restriction.
     *
     * @param resourceType import/export resource type key
     * @param primaryTable primary table name
     * @param label workbook resource name label
     * @param allowedTables tables that may appear in the workbook
     */
    public CatalogKind(String resourceType, String primaryTable, String label, List<String> allowedTables) {
        this(resourceType, primaryTable, label, allowedTables, null);
    }
}
