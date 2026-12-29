/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of foundation/db/handler.py {@code DBHandler} (DB operation handle interface).
 *
 * <p>Records are {@code Map<String, Object>} keyed by column name (Python returns ORM objects whose attributes are
 * the columns). Filters map column names to values: a scalar means equality ({@code null} means {@code IS NULL}),
 * a {@link java.util.Collection} or array means SQL {@code IN} semantics. A {@code null} filter map means no
 * filter.
 *
 * @since 2026-12-18
 */
public interface DbHandler {
    /** Default page size of {@link #listRecords}. */
    int DEFAULT_LIMIT = 100;

    /**
     * Establishes the database connection.
     */
    void connect();

    /**
     * Closes the database connection.
     */
    void disconnect();

    /**
     * Optional database bootstrap hook (create the database/schema/file location when missing). Python resolves it
     * with {@code getattr(db, "init_database", None)}; handlers without such a step keep this no-op.
     */
    default void initDatabase() {
        // No bootstrap step for this handler.
    }

    /**
     * Initialises a table (skipped when it exists, created otherwise).
     *
     * @param tableDef table definition
     */
    void initTable(TableDefinition tableDef);

    /**
     * Creates a record.
     *
     * @param tableName table name
     * @param data column values
     * @return the created record
     */
    Map<String, Object> create(String tableName, Map<String, ?> data);

    /**
     * Reads a record.
     *
     * @param tableName table name
     * @param filters filter conditions
     * @return the record or empty
     */
    Optional<Map<String, Object>> get(String tableName, Map<String, ?> filters);

    /**
     * Updates records.
     *
     * @param tableName table name
     * @param filters filter conditions
     * @param data values to set
     * @return the updated record or empty
     */
    Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters, Map<String, ?> data);

    /**
     * Deletes records.
     *
     * @param tableName table name
     * @param filters filter conditions
     * @return whether anything was deleted
     */
    boolean delete(String tableName, Map<String, ?> filters);

    /**
     * Lists records.
     *
     * @param tableName table name
     * @param filters filter conditions; a list/tuple/set value uses SQL {@code IN} semantics
     * @param limit maximum number of records
     * @param offset offset
     * @return records
     */
    List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset);

    /**
     * Lists records with the default limit (100) and offset (0).
     *
     * @param tableName table name
     * @param filters filter conditions or null
     * @return records
     */
    default List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters) {
        return listRecords(tableName, filters, DEFAULT_LIMIT, 0);
    }

    /**
     * Lists records without filters with the default limit (100) and offset (0).
     *
     * @param tableName table name
     * @return records
     */
    default List<Map<String, Object>> listRecords(String tableName) {
        return listRecords(tableName, null, DEFAULT_LIMIT, 0);
    }

    /**
     * Lists records ordered by a string spec ({@code "field"}, {@code "field DESC"} or {@code "-field"}). Only the
     * SQL handlers support ordering (Python: {@code SQLAlchemyHandler.list_records(order_by=...)}).
     *
     * @param tableName table name
     * @param filters filter conditions or null
     * @param limit maximum number of records
     * @param offset offset
     * @param orderBy order spec, null/empty for none
     * @return records
     */
    default List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset,
            String orderBy) {
        throw new UnsupportedOperationException("order_by is not supported by " + getClass().getSimpleName());
    }

    /**
     * Lists records ordered by (field, descending) pairs.
     *
     * @param tableName table name
     * @param filters filter conditions or null
     * @param limit maximum number of records
     * @param offset offset
     * @param orderBy list of (field, isDesc) pairs, null/empty for none
     * @return records
     */
    default List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset,
            List<Map.Entry<String, Boolean>> orderBy) {
        throw new UnsupportedOperationException("order_by is not supported by " + getClass().getSimpleName());
    }

    /**
     * Counts records matching the filters ({@code SELECT COUNT(*)} semantics).
     *
     * @param tableName table name
     * @param filters filter conditions; null or empty counts the whole table; a list/tuple/set value uses SQL
     *     {@code IN} semantics
     * @return number of records
     */
    long countRecords(String tableName, Map<String, ?> filters);

    /**
     * Counts every record of a table.
     *
     * @param tableName table name
     * @return number of records
     */
    default long countRecords(String tableName) {
        return countRecords(tableName, null);
    }
}
