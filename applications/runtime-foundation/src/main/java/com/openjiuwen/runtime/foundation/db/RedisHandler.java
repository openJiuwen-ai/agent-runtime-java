/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Port of foundation/db/redis_handler.py {@code RedisHandler} (Redis database handle).
 *
 * <p>Rows are Redis hashes at {@code <table>:<primary key>}; the primary key is {@code deployment_id} or
 * {@code id}; the insertion order is kept in the list {@code <table>:list}; ids come from
 * {@code <table>:id_counter}; {@code <table>:columns} holds the JSON column list. Values are stored with Python
 * {@code str()} semantics (datetime as isoformat, dict as JSON, None as an empty string) and read back as strings
 * (empty string = None).
 *
 * <p>The Python handler builds its own client from host/port/db/password; the Java port takes a Spring
 * {@link StringRedisTemplate} built by the application (connection settings live there).
 *
 * @since 2026-12-18
 */
public class RedisHandler implements DbHandler {
    private static final long COUNT_ALL_LIMIT = Integer.MAX_VALUE;

    private final StringRedisTemplate client;
    private final Clock clock;
    private final Map<String, String> tablePrefixes = new ConcurrentHashMap<>();
    private final Map<String, List<String>> tableColumns = new ConcurrentHashMap<>();
    private final Map<String, String> idCounters = new ConcurrentHashMap<>();

    /**
     * Creates the handler.
     *
     * @param client Redis template (decoded string responses)
     */
    public RedisHandler(StringRedisTemplate client) {
        this(client, Clock.systemUTC());
    }

    /**
     * Creates the handler with an explicit clock (timestamps of created_at / updated_at).
     *
     * @param client Redis template
     * @param clock clock
     */
    public RedisHandler(StringRedisTemplate client, Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void connect() {
        // The template's connection factory manages connections lazily.
    }

    @Override
    public void disconnect() {
        // The connection factory is owned by the application context.
    }

    /**
     * Initialises a table (Redis only records the table structure).
     *
     * @param tableDef table definition
     */
    @Override
    public void initTable(TableDefinition tableDef) {
        String tableName = tableDef.tableName();
        tablePrefixes.put(tableName, tableName + ":");
        tableColumns.put(tableName, tableDef.getColumnNames());
        idCounters.put(tableName, tableName + ":id_counter");
        client.opsForValue().set(tableName + ":columns", JsonColumnCodec.dumps(tableColumns.get(tableName)));
    }

    private long getNextId(String tableName) {
        Long next = client.opsForValue().increment(idCounters.get(tableName));
        return next == null ? 0L : next;
    }

    private String nowIso() {
        return DbValues.pyIsoformat(LocalDateTime.now(clock.withZone(ZoneOffset.UTC)), 'T');
    }

    private static String serializeValue(Object value) {
        if (value instanceof LocalDateTime) {
            return DbValues.pyIsoformat((LocalDateTime) value, 'T');
        }
        if (value instanceof TemporalAccessor) {
            return value.toString();
        }
        if (value instanceof Map) {
            return JsonColumnCodec.dumps(value);
        }
        if (value == null) {
            return "";
        }
        return PyCompat.str(value);
    }

    private static Object deserializeValue(String value) {
        if (value.isEmpty()) {
            Object none = null;
            return none;
        }
        return value;
    }

    private String requirePrefix(String tableName) {
        String prefix = tablePrefixes.get(tableName);
        if (prefix == null) {
            throw new IllegalArgumentException("Table " + tableName + " not initialized");
        }
        return prefix;
    }

    private static Optional<Object> primaryKey(Map<String, ?> data) {
        Object pk = PyCompat.or(data.get("deployment_id"), data.get("id"));
        return PyCompat.truthy(pk) ? Optional.of(pk) : Optional.empty();
    }

    @Override
    public Map<String, Object> create(String tableName, Map<String, ?> data) {
        String prefix = requirePrefix(tableName);
        Map<String, Object> record = new LinkedHashMap<>(data);
        Object recordId = PyCompat.truthy(record.get("id")) ? record.get("id") : getNextId(tableName);
        record.put("id", recordId);
        if (record.get("created_at") == null) {
            record.put("created_at", nowIso());
        }
        if (record.get("updated_at") == null) {
            record.put("updated_at", nowIso());
        }
        Object primaryKey = PyCompat.or(record.get("deployment_id"), record.get("id"));
        String key = prefix + PyCompat.str(primaryKey);
        Map<String, String> mapping = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : record.entrySet()) {
            mapping.put(entry.getKey(), serializeValue(entry.getValue()));
        }
        client.opsForHash().putAll(key, mapping);
        client.opsForList().rightPush(tableName + ":list", PyCompat.str(primaryKey));
        return record;
    }

    @Override
    public Optional<Map<String, Object>> get(String tableName, Map<String, ?> filters) {
        String prefix = requirePrefix(tableName);
        Optional<Object> primaryKey = primaryKey(filters);
        if (primaryKey.isEmpty()) {
            return Optional.empty();
        }
        Map<Object, Object> data = client.opsForHash().entries(prefix + PyCompat.str(primaryKey.get()));
        if (data == null || data.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> entry : data.entrySet()) {
            out.put(String.valueOf(entry.getKey()), deserializeValue(String.valueOf(entry.getValue())));
        }
        return Optional.of(out);
    }

    @Override
    public Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters, Map<String, ?> data) {
        String prefix = requirePrefix(tableName);
        Optional<Object> primaryKey = primaryKey(filters);
        if (primaryKey.isEmpty()) {
            return Optional.empty();
        }
        String key = prefix + PyCompat.str(primaryKey.get());
        Map<Object, Object> existing = client.opsForHash().entries(key);
        if (existing == null || existing.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> values = new LinkedHashMap<>(data);
        values.put("updated_at", nowIso());
        Map<String, String> mapping = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            mapping.put(entry.getKey(), serializeValue(entry.getValue()));
        }
        client.opsForHash().putAll(key, mapping);
        return get(tableName, filters);
    }

    @Override
    public boolean delete(String tableName, Map<String, ?> filters) {
        String prefix = requirePrefix(tableName);
        Optional<Object> primaryKey = primaryKey(filters);
        if (primaryKey.isEmpty()) {
            return false;
        }
        String key = prefix + PyCompat.str(primaryKey.get());
        Boolean result = client.delete(key);
        client.opsForList().remove(tableName + ":list", 0, PyCompat.str(primaryKey.get()));
        return Boolean.TRUE.equals(result);
    }

    @Override
    public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset) {
        requirePrefix(tableName);
        return listRange(tableName, filters, offset, (long) offset + limit - 1);
    }

    private List<Map<String, Object>> listRange(String tableName, Map<String, ?> filters, long start, long end) {
        List<String> keys = client.opsForList().range(tableName + ":list", start, end);
        List<Map<String, Object>> records = new ArrayList<>();
        if (keys == null) {
            return records;
        }
        for (String key : keys) {
            Optional<Map<String, Object>> record = get(tableName, Map.of("deployment_id", key));
            if (record.isEmpty()) {
                continue;
            }
            if (filters == null || filters.isEmpty() || matches(record.get(), filters)) {
                records.add(record.get());
            }
        }
        return records;
    }

    private static boolean matches(Map<String, Object> record, Map<String, ?> filters) {
        for (Map.Entry<String, ?> entry : filters.entrySet()) {
            if (!Objects.equals(record.get(entry.getKey()), entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Same filter semantics as {@link #listRecords}; counts by walking the list key (beware of large data sets).
     *
     * @param tableName table name
     * @param filters filter conditions or null
     * @return number of matching records
     */
    @Override
    public long countRecords(String tableName, Map<String, ?> filters) {
        requirePrefix(tableName);
        return listRange(tableName, filters, 0, COUNT_ALL_LIMIT - 1).size();
    }
}
