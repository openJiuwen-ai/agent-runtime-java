/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;

/**
 * Port of manager_server/core/import_export/registry.py behaviour ({@code AdapterRegistry}).
 *
 * @since 2026-12-18
 */
class AdapterRegistryTest {

    private static ImportExportAdapter adapter(String type) {
        return new ImportExportAdapter() {
            @Override
            public String resourceType() {
                return type;
            }

            @Override
            public WorkbookData export(ImportExportContext context, String resourceId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Map<String, Object> preflight(ImportExportContext context, WorkbookData workbook) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Map<String, Object> apply(ImportExportContext context, WorkbookData workbook) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void register_mixedCaseTypes_lookupIsCaseInsensitiveAndFormatsSorted() {
        // Given
        AdapterRegistry registry = new AdapterRegistry();
        ImportExportAdapter model = adapter(" Model ");
        registry.register(adapter("cluster"));
        registry.register(model);

        // When
        ImportExportAdapter found = registry.get("MODEL ");

        // Then
        assertThat(found).isSameAs(model);
        assertThat(registry.formats()).containsExactly("cluster", "model");
    }

    @Test
    void register_blankOrDuplicateType_rejected() {
        // Given
        AdapterRegistry registry = new AdapterRegistry();
        registry.register(adapter("cluster"));

        // When / Then
        assertThatThrownBy(() -> registry.register(adapter("  ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("resource_type is required");
        assertThatThrownBy(() -> registry.register(adapter("Cluster")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("import/export adapter already registered: cluster");
    }

    @Test
    void get_unknownType_raisesKeyErrorTextQuotedLikePython() {
        // Given
        AdapterRegistry registry = new AdapterRegistry();

        // When / Then: str(KeyError(msg)) renders the message in quotes.
        assertThatThrownBy(() -> registry.get(" Nope "))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("'unsupported import/export resource type: nope'");
    }
}
