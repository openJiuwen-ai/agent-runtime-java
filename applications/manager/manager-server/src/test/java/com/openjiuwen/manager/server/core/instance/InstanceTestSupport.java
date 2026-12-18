/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;

/**
 * Shared fixtures of the core/instance tests: lazy bean providers, a temporary SQLite database (Python
 * {@code SQLiteHandler(tmp_path / ...)}) and an in-memory handler mirroring the hand-written {@code _DB} / {@code
 * _Store} fakes of the Python tests.
 *
 * @since 2026-12-18
 */
public final class InstanceTestSupport {
    private InstanceTestSupport() {
    }

    /**
     * Wraps a bean in an {@link ObjectProvider} whose {@code getObject()} returns it.
     *
     * @param bean bean (may be a Mockito mock)
     * @param <T> bean type
     * @return provider
     */
    @SuppressWarnings("unchecked")
    public static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(bean);
        return provider;
    }

    /**
     * Opens a connected SQLite handler with the instance_info and instance_link_binding tables.
     *
     * @param dir temporary directory
     * @return connected handler
     */
    public static DbHandler openSqlite(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("manager_ut.db").toString());
        handler.initDatabase();
        handler.connect();
        handler.initTable(InstanceModels.INSTANCE_INFO_TABLE_DEF);
        handler.initTable(LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF);
        return handler;
    }

    /**
     * Creates the module bean with the given collaborators (nulls are replaced by empty providers).
     *
     * @param collaborators log masking, endpoint, lifecycle, runtime sync, cluster identity, keys
     * @return module bean
     */
    @SuppressWarnings("unchecked")
    public static InstanceServiceModule module(Object... collaborators) {
        Object[] beans = new Object[6];
        System.arraycopy(collaborators, 0, beans, 0, Math.min(6, collaborators.length));
        return new InstanceServiceModule(
                provider((com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule) beans[0]),
                provider((com.openjiuwen.manager.server.managerconfigpush.Endpoint) beans[1]),
                provider((InstanceDataLifecycle) beans[2]),
                provider((com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync) beans[3]),
                provider((ClusterIdentity) beans[4]),
                provider((com.openjiuwen.manager.server.security.Keys) beans[5]));
    }

    /**
     * Mutable row helper.
     *
     * @param keyValues alternating keys and values
     * @return row map (nulls allowed)
     */
    public static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /**
     * In-memory {@link DbHandler}: {@code get}/{@code update}/{@code delete} act on the first row whose values equal
     * every filter, like the {@code _DB} fakes of the Python tests. Every update payload is recorded.
     */
    public static final class MemoryDbHandler implements DbHandler {
        /** Rows per table. */
        public final Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<>();

        /** Update payloads in call order. */
        public final List<Map<String, Object>> updates = new ArrayList<>();

        /**
         * Adds a row.
         *
         * @param table table name
         * @param row row values
         * @return the stored row
         */
        public Map<String, Object> put(String table, Map<String, Object> row) {
            Map<String, Object> stored = new LinkedHashMap<>(row);
            tables.computeIfAbsent(table, k -> new ArrayList<>()).add(stored);
            return stored;
        }

        private Optional<Map<String, Object>> find(String table, Map<String, ?> filters) {
            for (Map<String, Object> row : tables.getOrDefault(table, List.of())) {
                boolean match = true;
                if (filters != null) {
                    for (Map.Entry<String, ?> entry : filters.entrySet()) {
                        if (!java.util.Objects.equals(row.get(entry.getKey()), entry.getValue())) {
                            match = false;
                            break;
                        }
                    }
                }
                if (match) {
                    return Optional.of(row);
                }
            }
            return Optional.empty();
        }

        @Override
        public void connect() {
            // Nothing to connect: the store lives in memory.
        }

        @Override
        public void disconnect() {
            // Nothing to release: the store lives in memory.
        }

        @Override
        public void initTable(TableDefinition tableDef) {
            tables.computeIfAbsent(tableDef.tableName(), k -> new ArrayList<>());
        }

        @Override
        public Map<String, Object> create(String tableName, Map<String, ?> data) {
            return new LinkedHashMap<>(put(tableName, new LinkedHashMap<>(data)));
        }

        @Override
        public Optional<Map<String, Object>> get(String tableName, Map<String, ?> filters) {
            return find(tableName, filters).map(LinkedHashMap::new);
        }

        @Override
        public Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters, Map<String, ?> data) {
            updates.add(new LinkedHashMap<>(data));
            Optional<Map<String, Object>> found = find(tableName, filters);
            found.ifPresent(row -> row.putAll(data));
            return found.map(LinkedHashMap::new);
        }

        @Override
        public boolean delete(String tableName, Map<String, ?> filters) {
            Optional<Map<String, Object>> found = find(tableName, filters);
            found.ifPresent(row -> tables.get(tableName).remove(row));
            return found.isPresent();
        }

        @Override
        public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit,
                int offset) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : tables.getOrDefault(tableName, List.of())) {
                boolean match = true;
                if (filters != null) {
                    for (Map.Entry<String, ?> entry : filters.entrySet()) {
                        if (!java.util.Objects.equals(row.get(entry.getKey()), entry.getValue())) {
                            match = false;
                            break;
                        }
                    }
                }
                if (match) {
                    out.add(new LinkedHashMap<>(row));
                }
            }
            return out.subList(Math.min(offset, out.size()), Math.min(offset + limit, out.size()));
        }

        @Override
        public long countRecords(String tableName, Map<String, ?> filters) {
            return listRecords(tableName, filters, Integer.MAX_VALUE, 0).size();
        }
    }
}
