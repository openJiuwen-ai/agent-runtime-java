/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared fixtures of the instance resource tests (port of the SQLite part of tests/unit_tests/manager/conftest.py).
 *
 * @since 2026-12-18
 */
final class InstanceResourceTestSupport {
    /** Fixed "now" of the tests. */
    static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    private InstanceResourceTestSupport() {
    }

    /**
     * Opens a SQLite database in a temp file with the given tables.
     *
     * @param dir temp directory
     * @param tables tables to create
     * @return connected handler
     */
    static DbHandler openSqlite(Path dir, TableDefinition... tables) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("manager_ut.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition table : tables) {
            handler.initTable(table);
        }
        return handler;
    }

    /**
     * Fixed clock at {@link #NOW}.
     *
     * @return clock
     */
    static Clock fixedClock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    /**
     * Provider that holds the given clock.
     *
     * @param clock clock
     * @return provider
     */
    static ObjectProvider<Clock> clockProvider(Clock clock) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("clock", clock);
        return factory.getBeanProvider(Clock.class);
    }

    /**
     * Provider without any clock bean (the service falls back to the system clock).
     *
     * @return provider
     */
    static ObjectProvider<Clock> noClock() {
        return new StaticListableBeanFactory().getBeanProvider(Clock.class);
    }

    /**
     * Builds a mutable row from key/value pairs (null values allowed).
     *
     * @param kv alternating keys and values
     * @return row
     */
    static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }
}
