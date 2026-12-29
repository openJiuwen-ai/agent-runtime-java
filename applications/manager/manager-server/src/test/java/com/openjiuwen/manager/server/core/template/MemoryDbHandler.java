/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.springframework.dao.DuplicateKeyException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * In-memory {@link DbHandler} used by the template service tests; the Java counterpart of the
 * {@code _MemoryHandler} / {@code _FakeHandler} classes of the Python unit tests.
 *
 * <p>Rows are stored per table as maps; every call is recorded so tests can assert what was written (Python
 * {@code handler.created / updated / deleted}). Filters match by equality, a Boolean filter matches by
 * truthiness. An optional case-insensitive unique column per table emulates the database unique index on
 * template names (raises {@link DuplicateKeyException}, the Spring form of SQLAlchemy {@code IntegrityError}).
 *
 * @since 2026-12-18
 */
class MemoryDbHandler implements DbHandler {
    /** One recorded write call. */
    record Call(String table, Map<String, Object> filters, Map<String, Object> payload) {
    }

    final Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<>();

    final List<Call> created = new ArrayList<>();

    final List<Call> updated = new ArrayList<>();

    final List<Call> deleted = new ArrayList<>();

    /** Table name to the column that must be unique ignoring case and surrounding blanks. */
    final Map<String, String> uniqueCi = new LinkedHashMap<>();

    /** Number of listRecords calls, per table. */
    final Map<String, Integer> listCalls = new LinkedHashMap<>();

    private long nextId = 1;

    /**
     * Adds a row as is (a copy is stored); assigns an {@code id} when absent.
     *
     * @param table table name
     * @param row row values
     * @return this handler
     */
    MemoryDbHandler seed(String table, Map<String, Object> row) {
        Map<String, Object> copy = new LinkedHashMap<>(row);
        copy.putIfAbsent("id", nextId);
        nextId = Math.max(nextId, ((Number) copy.get("id")).longValue()) + 1;
        rows(table).add(copy);
        return this;
    }

    /**
     * Returns the stored row (live reference) matching the filters, or null.
     *
     * @param table table name
     * @param filters filters
     * @return the row or null
     */
    Map<String, Object> row(String table, Map<String, ?> filters) {
        for (Map<String, Object> row : rows(table)) {
            if (matches(row, filters)) {
                return row;
            }
        }
        return null;
    }

    List<Map<String, Object>> rows(String table) {
        return tables.computeIfAbsent(table, key -> new ArrayList<>());
    }

    @Override
    public void connect() {
        // Nothing to connect.
    }

    @Override
    public void disconnect() {
        // Nothing to disconnect.
    }

    @Override
    public void initTable(TableDefinition tableDef) {
        rows(tableDef.tableName());
    }

    @Override
    public Map<String, Object> create(String tableName, Map<String, ?> data) {
        Map<String, Object> payload = new LinkedHashMap<>(data);
        assertUnique(tableName, payload, null);
        created.add(new Call(tableName, Map.of(), payload));
        Map<String, Object> row = new LinkedHashMap<>(payload);
        row.putIfAbsent("id", nextId++);
        rows(tableName).add(row);
        return new LinkedHashMap<>(row);
    }

    @Override
    public Optional<Map<String, Object>> get(String tableName, Map<String, ?> filters) {
        Map<String, Object> row = row(tableName, filters);
        return row == null ? Optional.empty() : Optional.of(new LinkedHashMap<>(row));
    }

    @Override
    public Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters, Map<String, ?> data) {
        Map<String, Object> payload = new LinkedHashMap<>(data);
        updated.add(new Call(tableName, new LinkedHashMap<>(filters), payload));
        Map<String, Object> row = row(tableName, filters);
        if (row == null) {
            return Optional.empty();
        }
        assertUnique(tableName, payload, row);
        row.putAll(payload);
        return Optional.of(new LinkedHashMap<>(row));
    }

    @Override
    public boolean delete(String tableName, Map<String, ?> filters) {
        deleted.add(new Call(tableName, new LinkedHashMap<>(filters), Map.of()));
        return rows(tableName).removeIf(row -> matches(row, filters));
    }

    @Override
    public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset) {
        return listRecords(tableName, filters, limit, offset, List.of());
    }

    @Override
    public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset,
            List<Map.Entry<String, Boolean>> orderBy) {
        listCalls.merge(tableName, 1, Integer::sum);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> row : rows(tableName)) {
            if (matches(row, filters)) {
                matched.add(row);
            }
        }
        if (orderBy != null) {
            for (int i = orderBy.size() - 1; i >= 0; i--) {
                Map.Entry<String, Boolean> term = orderBy.get(i);
                Comparator<Map<String, Object>> cmp = (a, b) -> compare(a.get(term.getKey()), b.get(term.getKey()));
                matched.sort(Boolean.TRUE.equals(term.getValue()) ? cmp.reversed() : cmp);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        int end = Math.min(matched.size(), offset + limit);
        for (int i = Math.max(offset, 0); i < end; i++) {
            out.add(new LinkedHashMap<>(matched.get(i)));
        }
        return out;
    }

    @Override
    public long countRecords(String tableName, Map<String, ?> filters) {
        return listRecords(tableName, filters, Integer.MAX_VALUE, 0).size();
    }

    private void assertUnique(String table, Map<String, Object> payload, Map<String, Object> self) {
        String column = uniqueCi.get(table);
        if (column == null || !payload.containsKey(column)) {
            return;
        }
        String key = Objects.toString(payload.get(column), "").strip().toLowerCase(Locale.ROOT);
        for (Map<String, Object> row : rows(table)) {
            if (row == self) {
                continue;
            }
            if (Objects.toString(row.get(column), "").strip().toLowerCase(Locale.ROOT).equals(key)) {
                throw new DuplicateKeyException("Duplicate entry");
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compare(Object a, Object b) {
        // Python fake handlers sort by (value is None, value): None last in ascending order.
        if (a == null || b == null) {
            return a == null ? (b == null ? 0 : 1) : -1;
        }
        return ((Comparable) a).compareTo(b);
    }

    private static boolean matches(Map<String, Object> row, Map<String, ?> filters) {
        if (filters == null) {
            return true;
        }
        for (Map.Entry<String, ?> filter : filters.entrySet()) {
            Object actual = row.get(filter.getKey());
            Object expected = filter.getValue();
            if (expected instanceof Boolean flag) {
                if (A2uiTemplate.truthy(actual) != flag) {
                    return false;
                }
            } else if (!Objects.equals(String.valueOf(actual), String.valueOf(expected))) {
                return false;
            }
        }
        return true;
    }
}
