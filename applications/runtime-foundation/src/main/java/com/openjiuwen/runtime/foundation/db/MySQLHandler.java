/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * Port of foundation/db/mysql_handler.py {@code MySQLHandler} (MySQL / MariaDB database handle).
 *
 * <p>Connection parameters may be given explicitly; a {@code null} parameter falls back to the environment
 * variables of the Python {@code settings} ({@code RUNTIME_DB_HOST}, {@code RUNTIME_DB_PORT},
 * {@code RUNTIME_DB_NAME}, {@code RUNTIME_DB_USER}, {@code RUNTIME_DB_PASSWORD}). Requires a MySQL or MariaDB JDBC
 * driver accepting {@code jdbc:mysql://} URLs at runtime.
 *
 * @since 2026-12-18
 */
public class MySQLHandler extends SQLAlchemyHandler {
    private static final Logger LOG = LoggerFactory.getLogger(MySQLHandler.class);
    private static final int MILLIS_PER_SECOND = 1000;

    private final String host;
    private final Integer port;
    private final String database;
    private final String user;
    private final String password;

    /**
     * Creates the handler; null parameters fall back to the RUNTIME_DB_* environment variables.
     *
     * @param host server host
     * @param port server port
     * @param database database name
     * @param user user name
     * @param password password
     */
    public MySQLHandler(String host, Integer port, String database, String user, String password) {
        this(new Resolved(host, port, database, user, password));
    }

    /**
     * Creates the handler entirely from the RUNTIME_DB_* environment variables.
     */
    public MySQLHandler() {
        this(null, null, null, null, null);
    }

    private MySQLHandler(Resolved r) {
        super("jdbc:mysql://" + r.host + ":" + r.port + "/" + r.database, credentials(r.user, r.password));
        this.host = r.host;
        this.port = r.port;
        this.database = r.database;
        this.user = r.user;
        this.password = r.password;
    }

    private static Map<String, Object> credentials(String user, String password) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("user", user == null ? "" : user);
        args.put("password", password == null ? "" : password);
        return args;
    }

    /**
     * Server host.
     *
     * @return host
     */
    public String getHost() {
        return host;
    }

    /**
     * Server port.
     *
     * @return port
     */
    public Integer getPort() {
        return port;
    }

    /**
     * Database name.
     *
     * @return database
     */
    public String getDatabase() {
        return database;
    }

    /**
     * User name.
     *
     * @return user
     */
    public String getUser() {
        return user;
    }

    /**
     * Initialises the MySQL database (skipped when it exists, created otherwise).
     */
    @Override
    public void initDatabase() {
        String databaseName = database == null ? "" : database.strip();
        if (databaseName.isEmpty()) {
            LOG.warn("No database name configured, skipping init_database");
            return;
        }
        String quotedName = "`" + databaseName.replace("`", "``") + "`";
        String serverUrl = "jdbc:mysql://" + host + ":" + port + "/";
        Properties props = new Properties();
        props.setProperty("user", user == null ? "" : user);
        props.setProperty("password", password == null ? "" : password);
        props.setProperty("connectTimeout", String.valueOf(EngineOptions.getConnectTimeout() * MILLIS_PER_SECOND));
        String sql = "CREATE DATABASE IF NOT EXISTS " + quotedName;
        try (Connection con = DriverManager.getConnection(serverUrl, props);
                Statement stmt = con.createStatement()) {
            stmt.execute(sql);
        } catch (SQLException e) {
            throw new UncategorizedSQLException("init_database", sql, e);
        }
        LOG.info("MySQL database ensured: database={}", databaseName);
    }

    /** Explicit parameters with the settings (environment) fallback applied. */
    private static final class Resolved {
        private final String host;
        private final Integer port;
        private final String database;
        private final String user;
        private final String password;

        Resolved(String host, Integer port, String database, String user, String password) {
            this.host = host != null ? host : System.getenv("RUNTIME_DB_HOST");
            this.port = port != null ? port : parsePort(System.getenv("RUNTIME_DB_PORT"));
            this.database = database != null ? database : System.getenv("RUNTIME_DB_NAME");
            this.user = user != null ? user : System.getenv("RUNTIME_DB_USER");
            this.password = password != null ? password : System.getenv("RUNTIME_DB_PASSWORD");
        }

        private static Integer parsePort(String raw) {
            if (raw == null || raw.isBlank()) {
                Integer none = null;
                return none;
            }
            return Integer.valueOf(raw.strip());
        }
    }
}
