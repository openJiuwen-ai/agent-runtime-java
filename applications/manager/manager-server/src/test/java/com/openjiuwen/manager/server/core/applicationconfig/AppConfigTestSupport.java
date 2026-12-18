/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.ApplicationConfigModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * Shared fixtures of the application-config tests: a mocked Gateway push client (Python tests patch
 * {@code gateway_request}), a fixed clock and a SQLite database with the application-config tables (Python
 * {@code conftest.py} uses a SQLite file through {@code SQLiteHandler}).
 *
 * @since 2026-12-18
 */
final class AppConfigTestSupport {
    /** Fixed "now" used by the services under test. */
    static final Instant NOW = Instant.parse("2026-12-18T10:00:00.123456Z");

    private static final List<TableDefinition> TABLES = List.of(
            ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF,
            ApplicationConfigModels.CRON_POLICY_TABLE_DEF,
            ApplicationConfigModels.USER_PREFERENCE_DEFAULT_TABLE_DEF,
            ApplicationConfigModels.MODEL_RESPONSE_LANGUAGE_DEFAULT_TABLE_DEF,
            ApplicationConfigModels.LOGGING_CONFIG_TABLE_DEF,
            ApplicationConfigModels.CONTENT_MASKING_CONFIG_TABLE_DEF,
            ApplicationConfigModels.TASK_MEMORY_CONFIG_TABLE_DEF,
            ApplicationConfigModels.MEMORY_CONFIG_TABLE_DEF,
            ApplicationConfigModels.AUDIT_LOG_CONFIG_TABLE_DEF);

    private AppConfigTestSupport() {
    }

    /**
     * Clock provider returning a fixed UTC clock at {@link #NOW}.
     *
     * @return the provider
     */
    static ObjectProvider<Clock> fixedClock() {
        return new StaticListableBeanFactory(Map.of("clock", Clock.fixed(NOW, ZoneOffset.UTC)))
                .getBeanProvider(Clock.class);
    }

    /**
     * Push client mock that acknowledges every request like the Python {@code _GatewayAckSimulator}.
     *
     * @return the mock
     */
    static Client ackingClient() {
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack());
        return client;
    }

    /**
     * Gateway acknowledgement {@code {"success_flag": true, "result": {}, "transport": "http"}}.
     *
     * @return the acknowledgement
     */
    static Map<String, Object> ack() {
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("success_flag", true);
        ack.put("result", new LinkedHashMap<>());
        ack.put("transport", "http");
        return ack;
    }

    /**
     * Opens a SQLite database file in {@code dir} with every application-config table created.
     *
     * @param dir temporary directory
     * @return the connected handler
     */
    static DbHandler sqlite(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("manager.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition table : TABLES) {
            handler.initTable(table);
        }
        return handler;
    }

    /**
     * Builds a mutable row map from alternating key/value arguments (values may be {@code null}).
     *
     * @param keyValues alternating keys and values
     * @return the row
     */
    static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }
}
