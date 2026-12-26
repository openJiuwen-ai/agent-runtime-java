/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.IncorrectResultSizeDataAccessException;

/**
 * Port of foundation/tests/unit_tests/test_sqlite_handler.py (SQLite handler unit tests).
 *
 * @since 2026-12-18
 */
class SQLiteHandlerTest {
    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private TableDefinition testTableDef;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("test_sqlite.db").toString());
        handler.connect();
        testTableDef = new TableDefinition("test_table", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("name", "string").length(100).nullable(false),
                ColumnDefinition.of("value", "string").length(255).nullable(true)),
                List.of(new IndexDefinition(List.of("name"), false)));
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

    private Set<List<Object>> indexSignatures(String table) {
        Set<List<Object>> out = new HashSet<>();
        for (Map<String, Object> index : handler.inspectIndexes(table)) {
            out.add(List.of(index.get("name"), index.get("unique")));
        }
        return out;
    }

    @Test
    void connect_memoryDatabase_createsEngineAndTransactionTemplate() {
        // Given
        SQLiteHandler memory = new SQLiteHandler(":memory:");

        // When
        memory.connect();

        // Then
        assertThat(memory.getEngine()).isNotNull();
        assertThat(memory.getTransactionTemplate()).isNotNull();
        memory.disconnect();
    }

    @Test
    void getTable_registeredTable_returnsDefinition() {
        // Given
        handler.initTable(testTableDef);

        // When
        TableDefinition table = handler.getTable(testTableDef.tableName());

        // Then
        assertThat(table.tableName()).isEqualTo(testTableDef.tableName());
    }

    @Test
    void getTable_unregisteredTable_throwsNotInitialized() {
        // Given / When / Then
        assertThatThrownBy(() -> handler.getTable("missing_table"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not initialized");
    }

    @Test
    void initTable_newTable_registersTable() {
        // Given / When
        handler.initTable(testTableDef);

        // Then
        assertThat(handler.isTableRegistered("test_table")).isTrue();
        assertThat(handler.hasTable("test_table")).isTrue();
    }

    @Test
    void initTable_existingTableMissingIndex_addsOnlyDeclaredIndex() {
        // Given: an existing table without the declared index
        TableDefinition withoutIndex = new TableDefinition("existing_table", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true),
                ColumnDefinition.of("name", "string").length(100).nullable(false)));
        handler.initTable(withoutIndex);
        TableDefinition withIndex = new TableDefinition("existing_table", withoutIndex.columns(),
                List.of(new IndexDefinition(List.of("name"), true, "uq_existing_table_name")));

        // When
        handler.initTable(withIndex);

        // Then
        assertThat(indexSignatures("existing_table")).containsExactly(List.of("uq_existing_table_name", true));
    }

    @Test
    void initTable_equivalentIndexWithLegacyName_isNotCreatedAgain() {
        // Given: an equivalent index under a different (legacy) name
        TableDefinition legacy = new TableDefinition("legacy_index_table", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true),
                ColumnDefinition.of("name", "string").length(100).nullable(false)),
                List.of(new IndexDefinition(List.of("name"), true, "uq_legacy_name")));
        handler.initTable(legacy);
        TableDefinition current = new TableDefinition("legacy_index_table", legacy.columns(),
                List.of(new IndexDefinition(List.of("name"), true, "uq_current_name")));

        // When
        handler.initTable(current);

        // Then
        Set<Object> names = new HashSet<>();
        for (Map<String, Object> index : handler.inspectIndexes("legacy_index_table")) {
            names.add(index.get("name"));
        }
        assertThat(names).containsExactly("uq_legacy_name");
    }

    @Test
    void initTable_nonUniqueIndexOnSameColumns_stillCreatesUniqueIndex() {
        // Given: a plain index on the same column cannot replace a declared unique index
        TableDefinition nonUnique = new TableDefinition("index_constraint_table", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true),
                ColumnDefinition.of("name", "string").length(100).nullable(false)),
                List.of(new IndexDefinition(List.of("name"), false, "ix_non_unique_name")));
        handler.initTable(nonUnique);
        TableDefinition unique = new TableDefinition("index_constraint_table", nonUnique.columns(),
                List.of(new IndexDefinition(List.of("name"), true, "uq_unique_name")));

        // When
        handler.initTable(unique);

        // Then
        assertThat(indexSignatures("index_constraint_table"))
                .containsExactlyInAnyOrder(List.of("ix_non_unique_name", false), List.of("uq_unique_name", true));
    }

    @Test
    void initTable_existingTableMissingNullableColumn_addsColumn() {
        // Given
        handler.initTable(new TableDefinition("evolving_table", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true))));
        TableDefinition evolved = new TableDefinition("evolving_table", TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("status", "string").length(16).nullable(false).defaultValue("new"))));

        // When
        handler.initTable(evolved);

        // Then
        assertThat(handler.inspectColumnNames("evolving_table"))
                .containsExactly("id", "status", "reserve1", "reserve2", "reserve3", "reserve4", "reserve5");
    }

    @Test
    void create_validData_returnsRecordWithGeneratedId() {
        // Given
        handler.initTable(testTableDef);

        // When
        Map<String, Object> record = handler.create("test_table", row("name", "test_name", "value", "test_value"));

        // Then
        assertThat(record.get("name")).isEqualTo("test_name");
        assertThat(record.get("value")).isEqualTo("test_value");
        assertThat(record.get("id")).isNotNull();
    }

    @Test
    void create_unknownColumn_throwsInvalidKeyword() {
        // Given
        handler.initTable(testTableDef);

        // When / Then
        assertThatThrownBy(() -> handler.create("test_table", row("name", "n", "bogus", 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'bogus' is an invalid keyword argument for Test_tableRecord");
    }

    @Test
    void get_existingId_returnsRecord() {
        // Given
        handler.initTable(testTableDef);
        Map<String, Object> created = handler.create("test_table", row("name", "get_test", "value", "get_value"));

        // When
        Map<String, Object> record = handler.get("test_table", row("id", created.get("id"))).orElseThrow();

        // Then
        assertThat(record.get("name")).isEqualTo("get_test");
        assertThat(record.get("value")).isEqualTo("get_value");
    }

    @Test
    void update_newValue_returnsUpdatedRecord() {
        // Given
        handler.initTable(testTableDef);
        Map<String, Object> created = handler.create("test_table", row("name", "update_test", "value", "old_value"));

        // When
        Map<String, Object> updated = handler.update("test_table", row("id", created.get("id")),
                row("value", "new_value")).orElseThrow();

        // Then
        assertThat(updated.get("value")).isEqualTo("new_value");
    }

    @Test
    void update_incrementWithPrimaryKeyFilter_rereadsUpdatedRowByPrimaryKey() {
        // Given
        handler.initTable(new TableDefinition("test_increment_pk", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("status", "string").length(32).nullable(false),
                ColumnDefinition.of("revision", "integer").nullable(false))));
        Map<String, Object> first = handler.create("test_increment_pk", row("status", "pending", "revision", 3));
        handler.create("test_increment_pk", row("status", "pending", "revision", 9));

        // When
        Map<String, Object> updated = handler.update("test_increment_pk",
                row("id", first.get("id"), "status", "pending", "revision", 3),
                row("status", "done", "revision", ColumnIncrement.INSTANCE)).orElseThrow();

        // Then
        assertThat(updated.get("id")).isEqualTo(first.get("id"));
        assertThat(updated.get("status")).isEqualTo("done");
        assertThat(updated.get("revision")).isEqualTo(4);
        Map<String, Object> other = handler.get("test_increment_pk", row("revision", 9)).orElseThrow();
        assertThat(other.get("status")).isEqualTo("pending");
    }

    @Test
    void update_incrementWithoutStableFilter_throwsMultipleResults() {
        // Given: only the incremented column filters and the table holds several rows
        handler.initTable(new TableDefinition("test_increment_unstable", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("revision", "integer").nullable(false))));
        Map<String, Object> created = handler.create("test_increment_unstable", row("revision", 3));
        handler.create("test_increment_unstable", row("revision", 8));

        // When / Then
        assertThatThrownBy(() -> handler.update("test_increment_unstable", row("revision", 3),
                row("revision", ColumnIncrement.INSTANCE)))
                .isInstanceOf(IncorrectResultSizeDataAccessException.class);
        Map<String, Object> stored = handler.get("test_increment_unstable", row("id", created.get("id")))
                .orElseThrow();
        assertThat(stored.get("revision")).isEqualTo(4);
    }

    @Test
    void update_singletonWithEmptyFilters_rereadsTheSingleRow() {
        // Given
        handler.initTable(new TableDefinition("test_singleton", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("limit_value", "integer").nullable(false),
                ColumnDefinition.of("revision", "integer").nullable(false))));
        Map<String, Object> created = handler.create("test_singleton", row("limit_value", 5, "revision", 3));

        // When
        Map<String, Object> plain = handler.update("test_singleton", row(), row("limit_value", 6)).orElseThrow();
        Map<String, Object> bumped = handler.update("test_singleton", row("revision", 3),
                row("revision", ColumnIncrement.INSTANCE)).orElseThrow();

        // Then
        assertThat(plain.get("id")).isEqualTo(created.get("id"));
        assertThat(plain.get("limit_value")).isEqualTo(6);
        assertThat(plain.get("revision")).isEqualTo(3);
        assertThat(bumped.get("id")).isEqualTo(created.get("id"));
        assertThat(bumped.get("revision")).isEqualTo(4);
    }

    @Test
    void update_incrementWithAmbiguousRemainingFilters_throwsMultipleResults() {
        // Given: after dropping the incremented column the filters match several rows
        handler.initTable(new TableDefinition("test_increment_ambiguous", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("status", "string").length(32).nullable(false),
                ColumnDefinition.of("revision", "integer").nullable(false))));
        Map<String, Object> first = handler.create("test_increment_ambiguous", row("status", "pending", "revision", 3));
        handler.create("test_increment_ambiguous", row("status", "pending", "revision", 9));

        // When / Then
        assertThatThrownBy(() -> handler.update("test_increment_ambiguous", row("status", "pending", "revision", 3),
                row("revision", ColumnIncrement.INSTANCE)))
                .isInstanceOf(IncorrectResultSizeDataAccessException.class);
        Map<String, Object> stored = handler.get("test_increment_ambiguous", row("id", first.get("id")))
                .orElseThrow();
        assertThat(stored.get("revision")).isEqualTo(4);
    }

    @Test
    void delete_existingRecord_returnsTrueAndRemovesRow() {
        // Given
        handler.initTable(testTableDef);
        Map<String, Object> created = handler.create("test_table", row("name", "delete_test", "value", "v"));

        // When
        boolean deleted = handler.delete("test_table", row("id", created.get("id")));

        // Then
        assertThat(deleted).isTrue();
        assertThat(handler.get("test_table", row("id", created.get("id")))).isEmpty();
    }

    @Test
    void listRecords_limitAndOffset_returnsPage() {
        // Given
        handler.initTable(testTableDef);
        handler.create("test_table", row("name", "list_test_1", "value", "value_1"));
        handler.create("test_table", row("name", "list_test_2", "value", "value_2"));
        handler.create("test_table", row("name", "list_test_3", "value", "value_3"));

        // When / Then
        assertThat(handler.listRecords("test_table", null, 10, 0)).hasSize(3);
        assertThat(handler.listRecords("test_table", null, 2, 0)).hasSize(2);
        assertThat(handler.listRecords("test_table", null, 2, 1)).hasSize(2);
    }

    private void createFruits() {
        handler.initTable(testTableDef);
        handler.create("test_table", row("name", "banana", "value", "b"));
        handler.create("test_table", row("name", "apple", "value", "a"));
        handler.create("test_table", row("name", "cherry", "value", "c"));
    }

    private static List<Object> column(List<Map<String, Object>> records, String key) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> r : records) {
            out.add(r.get(key));
        }
        return out;
    }

    @Test
    void listRecords_orderByStringAscending_sortsAscending() {
        // Given
        createFruits();

        // When
        List<Map<String, Object>> records = handler.listRecords("test_table", null, 100, 0, "name");

        // Then
        assertThat(column(records, "name")).containsExactly("apple", "banana", "cherry");
    }

    @Test
    void listRecords_orderByStringDesc_sortsDescending() {
        // Given
        createFruits();

        // When
        List<Map<String, Object>> records = handler.listRecords("test_table", null, 100, 0, "name DESC");

        // Then
        assertThat(column(records, "name")).containsExactly("cherry", "banana", "apple");
    }

    @Test
    void listRecords_orderByMinusPrefix_sortsDescending() {
        // Given
        createFruits();

        // When
        List<Map<String, Object>> records = handler.listRecords("test_table", null, 100, 0, "-name");

        // Then
        assertThat(column(records, "name")).containsExactly("cherry", "banana", "apple");
    }

    @Test
    void listRecords_orderByList_sortsByEveryField() {
        // Given
        handler.initTable(testTableDef);
        handler.create("test_table", row("name", "apple", "value", "z"));
        handler.create("test_table", row("name", "banana", "value", "a"));
        handler.create("test_table", row("name", "apple", "value", "a"));

        // When
        List<Map<String, Object>> records = handler.listRecords("test_table", null, 100, 0,
                List.of(Map.entry("name", false), Map.entry("value", true)));

        // Then: value descending inside the same name (z > a)
        assertThat(column(records, "name")).containsExactly("apple", "apple", "banana");
        assertThat(column(records, "value")).containsExactly("z", "a", "a");
    }

    @Test
    void listRecords_orderByWithLimit_returnsTopRows() {
        // Given
        handler.initTable(testTableDef);
        String[][] items = {{"alpha", "10"}, {"beta", "20"}, {"gamma", "30"}, {"delta", "40"}, {"epsilon", "50"}};
        for (String[] item : items) {
            handler.create("test_table", row("name", item[0], "value", item[1]));
        }

        // When
        List<Map<String, Object>> records = handler.listRecords("test_table", null, 3, 0, "-value");

        // Then
        assertThat(column(records, "value")).containsExactly("50", "40", "30");
    }

    @Test
    void create_jsonDatetimeBooleanAndSupplierDefault_roundTripsValues() {
        // Given
        Supplier<Object> emptyList = ArrayList::new;
        handler.initTable(new TableDefinition("typed_table", List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                ColumnDefinition.of("payload", "json").nullable(true),
                ColumnDefinition.of("members", "json").nullable(false).defaultValue(emptyList),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false))));
        LocalDateTime now = LocalDateTime.of(2026, 12, 18, 10, 30, 15, 123_456_000);
        Map<String, Object> payload = row("a", 1, "nested", List.of("x", "\u4e2d"));

        // When
        Map<String, Object> created = handler.create("typed_table", row("payload", payload, "created_at", now));

        // Then
        assertThat(created.get("payload")).isEqualTo(payload);
        assertThat(created.get("members")).isEqualTo(List.of());
        assertThat(created.get("enabled")).isEqualTo(true);
        assertThat(created.get("created_at")).isEqualTo(now);
        String stored = handler.getJdbcTemplate().queryForObject(
                "SELECT payload || '|' || created_at FROM typed_table", String.class);
        assertThat(stored).isEqualTo("{\"a\": 1, \"nested\": [\"x\", \"\\u4e2d\"]}|2026-12-18 10:30:15.123456");
    }

    @Test
    void get_unregisteredExistingTable_reflectsForReadButRejectsWrites() {
        // Given: a table created outside the handler registry
        handler.getJdbcTemplate().execute("CREATE TABLE foreign_table (id INTEGER PRIMARY KEY, label VARCHAR(10))");
        handler.getJdbcTemplate().update("INSERT INTO foreign_table (id, label) VALUES (1, 'x')");

        // When
        Map<String, Object> record = handler.get("foreign_table", row("id", 1)).orElseThrow();

        // Then
        assertThat(record.get("label")).isEqualTo("x");
        assertThat(handler.isTableRegistered("foreign_table")).isFalse();
        assertThatThrownBy(() -> handler.create("foreign_table", row("id", 2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Table foreign_table not initialized");
    }
}
