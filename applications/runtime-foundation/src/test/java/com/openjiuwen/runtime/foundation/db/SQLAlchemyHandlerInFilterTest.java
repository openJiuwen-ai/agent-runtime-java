/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Port of foundation/tests/unit_tests/test_sqlalchemy_handler_in_filter.py.
 *
 * @since 2026-12-18
 */
class SQLAlchemyHandlerInFilterTest {
    @TempDir
    Path tmp;

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void listRecords_listFilterValue_usesInSemantics() {
        // Given
        SQLiteHandler handler = new SQLiteHandler(tmp.resolve("nested/in_filter.db").toString());
        handler.initDatabase();
        handler.connect();
        handler.initTable(new TableDefinition("demo_template", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true))));
        handler.create("demo_template", row("cluster_id", "inst-1", "template_id", "t1", "enabled", true));
        handler.create("demo_template", row("cluster_id", "inst-1", "template_id", "t2", "enabled", true));
        handler.create("demo_template", row("cluster_id", "inst-1", "template_id", "t3", "enabled", false));

        // When
        List<Map<String, Object>> rows = handler.listRecords("demo_template",
                row("cluster_id", "inst-1", "enabled", true, "template_id", List.of("t1", "t2", "missing")), 100, 0);
        long count = handler.countRecords("demo_template",
                row("cluster_id", "inst-1", "template_id", List.of("t1", "t2")));

        // Then
        Set<Object> templateIds = new HashSet<>();
        for (Map<String, Object> r : rows) {
            templateIds.add(r.get("template_id"));
        }
        assertThat(templateIds).containsExactlyInAnyOrder("t1", "t2");
        assertThat(count).isEqualTo(2L);
        assertThat(handler.countRecords("demo_template", row("template_id", List.of()))).isZero();
        handler.disconnect();
    }
}
