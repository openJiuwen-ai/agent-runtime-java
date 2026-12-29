/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link SQLAlchemyHandler} on H2 (the in-memory test database of the Java applications).
 *
 * @since 2026-12-18
 */
class H2DialectHandlerTest {
    private SQLAlchemyHandler handler;

    @BeforeEach
    void setUp() {
        handler = new SQLAlchemyHandler("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        handler.connect();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void crud_h2Dialect_roundTripsTypedValues() {
        // Given
        handler.initTable(new TableDefinition("h2_table", TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("name", "string").length(64).nullable(false).unique(true),
                ColumnDefinition.of("body", "text"),
                ColumnDefinition.of("data", "json"),
                ColumnDefinition.of("ratio", "double"),
                ColumnDefinition.of("created_at", "datetime3"))),
                List.of(new IndexDefinition(List.of("name", "created_at")))));
        LocalDateTime at = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 6_000_000);

        // When
        Map<String, Object> created = handler.create("h2_table",
                row("name", "n1", "body", "long text", "data", row("k", List.of(1, 2)), "ratio", 0.5,
                        "created_at", at, "reserve2", 7L));
        Map<String, Object> updated = handler.update("h2_table", row("id", created.get("id")),
                row("data", null)).orElseThrow();

        // Then
        assertThat(created.get("id")).isEqualTo(1);
        assertThat(created.get("data")).isEqualTo(row("k", List.of(1, 2)));
        assertThat(created.get("ratio")).isEqualTo(0.5);
        assertThat(created.get("created_at")).isEqualTo(at);
        assertThat(created.get("reserve2")).isEqualTo(7L);
        assertThat(updated.get("data")).isNull();
        assertThat(handler.inspectIndexes("h2_table"))
                .anySatisfy(index -> assertThat(index.get("name")).isEqualTo("ix_h2_table_name_created_at"));
        assertThat(handler.countRecords("h2_table", row("body", null))).isZero();
    }
}
