/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import com.openjiuwen.runtime.foundation.db.dialects.Dialects;
import com.openjiuwen.runtime.foundation.db.dialects.GaussdbAsyncgaussdb;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of foundation/db/gaussdb_handler.py {@code GaussDBHandler} (GaussDB / openGauss database handle).
 *
 * <p>Python uses a custom {@code gaussdb+async_gaussdb} SQLAlchemy dialect that reuses the PostgreSQL asyncpg
 * adapter with the async-gaussdb driver. The Java port uses the openGauss / GaussDB JDBC driver
 * ({@code jdbc:opengauss://} or {@code jdbc:gaussdb://}) and the PostgreSQL dialect rules. Connection parameters
 * come from the RUNTIME_DB_* environment variables (Python {@code settings}).
 *
 * @since 2026-12-18
 */
public class GaussDBHandler extends SQLAlchemyHandler {
    /**
     * Creates the handler from RUNTIME_DB_HOST / RUNTIME_DB_PORT / RUNTIME_DB_NAME / RUNTIME_DB_USER /
     * RUNTIME_DB_PASSWORD.
     *
     * @throws IllegalStateException when no GaussDB/openGauss JDBC driver is on the classpath
     */
    public GaussDBHandler() {
        this(System.getenv("RUNTIME_DB_HOST"), System.getenv("RUNTIME_DB_PORT"), System.getenv("RUNTIME_DB_NAME"),
                System.getenv("RUNTIME_DB_USER"), System.getenv("RUNTIME_DB_PASSWORD"));
    }

    /**
     * Creates the handler with explicit parameters.
     *
     * @param host server host
     * @param port server port
     * @param database database name
     * @param user user name
     * @param password password
     * @throws IllegalStateException when no GaussDB/openGauss JDBC driver is on the classpath
     */
    public GaussDBHandler(String host, String port, String database, String user, String password) {
        super(url(host, port, database), credentials(user, password));
    }

    private static String url(String host, String port, String database) {
        Dialects.ensureAsyncGaussdbInstalled();
        Dialects.ensureGaussdbDialectRegistered();
        return GaussdbAsyncgaussdb.jdbcUrlPrefix() + host + ":" + port + "/" + database;
    }

    private static Map<String, Object> credentials(String user, String password) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("user", user == null ? "" : user);
        args.put("password", password == null ? "" : password);
        return args;
    }
}
