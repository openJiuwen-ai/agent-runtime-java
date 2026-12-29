/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * Port of foundation/db/postgresql_handler.py {@code PostgreSQLHandler} (PostgreSQL database handle).
 *
 * <p>Connection parameters are passed explicitly; the {@code jdbc:postgresql://} URL is assembled and delegated to
 * {@link SQLAlchemyHandler}. A non-public schema becomes the connection's {@code currentSchema} (the search_path
 * server setting of the Python handler). Requires the PostgreSQL JDBC driver at runtime.
 *
 * @since 2026-12-18
 */
public class PostgreSQLHandler extends SQLAlchemyHandler {
    /**
     * init_database race SQLSTATEs (several replicas starting at once): 42P04=duplicate_database,
     * 42P06=duplicate_schema, 42P07=duplicate_table (any relation: table/index/sequence), 42710=duplicate_object
     * (e.g. the implicit composite type of a table), 23505=unique_violation (the signature error of concurrent
     * CREATE DATABASE: it implicitly inserts a same-named row into pg_database and hits the unique index
     * pg_database_datname_index, reported as a unique violation instead of 42P04).
     */
    private static final Set<String> DB_RACE_SQLSTATES = Set.of("42P04", "42P06", "42P07", "42710", "23505");

    private static final Logger LOG = LoggerFactory.getLogger(PostgreSQLHandler.class);

    private final Params params;
    private String database;

    /**
     * PostgreSQL connection parameters (Python keyword arguments with their defaults in {@link #defaults()}).
     *
     * @param host server host (default 127.0.0.1)
     * @param port server port (default 5432)
     * @param database database name (default claw_manager)
     * @param schema schema (default public)
     * @param user user name (default postgres)
     * @param password password (default empty)
     */
    public record Params(String host, int port, String database, String schema, String user, String password) {
        /**
         * Python defaults: {@code host="127.0.0.1", port=5432, database="claw_manager", schema="public",
         * user="postgres", password=""}.
         *
         * @return default parameters
         */
        public static Params defaults() {
            return new Params("127.0.0.1", 5432, "claw_manager", "public", "postgres", "");
        }
    }

    /**
     * Handler with the default parameters.
     */
    public PostgreSQLHandler() {
        this(Params.defaults());
    }

    /**
     * Handler with explicit parameters.
     *
     * @param params connection parameters
     */
    public PostgreSQLHandler(Params params) {
        super("jdbc:postgresql://" + params.host() + ":" + params.port() + "/" + params.database(),
                connectArgs(params));
        this.params = params;
        this.database = params.database();
    }

    private static Map<String, Object> connectArgs(Params params) {
        Objects.requireNonNull(params, "params");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("user", params.user());
        args.put("password", params.password());
        if (params.schema() != null && !params.schema().isEmpty()
                && !"public".equals(params.schema().toLowerCase(Locale.ROOT))) {
            args.put("currentSchema", params.schema());
        }
        return args;
    }

    /**
     * Connection parameters.
     *
     * @return parameters
     */
    public Params getParams() {
        return params;
    }

    /**
     * Ensures the database and schema exist.
     */
    @Override
    public void initDatabase() {
        database = database == null ? "" : database.strip();
        if (database.isEmpty()) {
            LOG.warn("No database name configured, skipping init_database");
            return;
        }
        // Ensure the database exists, then the schema.
        ensurePgDb();
        ensurePgSchema();
    }

    private Connection autocommitConnection(String databaseName) throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", params.user());
        props.setProperty("password", params.password());
        // Connect/command timeouts use the same fallback as the main engine.
        props.setProperty("connectTimeout", String.valueOf(EngineOptions.getConnectTimeout()));
        props.setProperty("socketTimeout", String.valueOf(EngineOptions.getCommandTimeout()));
        Connection con = DriverManager.getConnection(
                "jdbc:postgresql://" + params.host() + ":" + params.port() + "/" + databaseName, props);
        // CREATE DATABASE cannot run inside a transaction: AUTOCOMMIT.
        con.setAutoCommit(true);
        return con;
    }

    /**
     * Executes a create-database/schema DDL and digests the race of several replicas as idempotent.
     *
     * <p>check-then-create races: another replica may have just created the same object; its success is this
     * replica's success, not an initialisation failure.
     */
    private void execDdlIdempotent(Connection con, String ddl, String method, String label, String name)
            throws SQLException {
        try (Statement stmt = con.createStatement()) {
            stmt.execute(ddl);
            LOG.info("PostgreSQL {} created: {}={}", label, label, name);
        } catch (SQLException exc) {
            String sqlstate = exc.getSQLState();
            if (!DB_RACE_SQLSTATES.contains(sqlstate)) {
                throw exc;
            }
            LOG.warn("{} raced with concurrent creator ({}={}, sqlstate={}), treated as idempotent",
                    method, label, name, sqlstate);
        }
    }

    /**
     * Ensures the target database exists. PostgreSQL has no {@code CREATE DATABASE IF NOT EXISTS}, so the default
     * {@code postgres} database is queried first; CREATE DATABASE needs AUTOCOMMIT.
     */
    private void ensurePgDb() {
        String sql = "SELECT 1 FROM pg_database WHERE datname = ?";
        try (Connection con = autocommitConnection("postgres")) {
            boolean exists;
            try (PreparedStatement ps = con.prepareStatement(sql)) {
                ps.setString(1, database);
                try (ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (!exists) {
                String quoted = database.replace("\"", "\"\"");
                execDdlIdempotent(con, "CREATE DATABASE \"" + quoted + "\"", "_ensure_pg_db", "database", database);
            } else {
                LOG.debug("PostgreSQL database already exists: database={}", database);
            }
        } catch (SQLException e) {
            throw new UncategorizedSQLException("_ensure_pg_db", sql, e);
        }
    }

    private void ensurePgSchema() {
        String schema = params.schema();
        if (schema == null || schema.isEmpty() || "public".equals(schema.toLowerCase(Locale.ROOT))) {
            return;
        }
        String sql = "SELECT 1 FROM information_schema.schemata WHERE schema_name = ?";
        try (Connection con = autocommitConnection(database)) {
            boolean exists;
            try (PreparedStatement ps = con.prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (!exists) {
                // Escape double quotes to prevent identifier injection.
                String quotedSchema = schema.replace("\"", "\"\"");
                execDdlIdempotent(con, "CREATE SCHEMA \"" + quotedSchema + "\"", "_ensure_pg_schema", "schema",
                        schema);
            } else {
                LOG.debug("PostgreSQL schema already exists: schema={}", schema);
            }
        } catch (SQLException e) {
            throw new UncategorizedSQLException("_ensure_pg_schema", sql, e);
        }
    }

    /**
     * PostgreSQL type mapping: datetime uses TIMESTAMP WITH TIME ZONE.
     *
     * @param colDef column definition
     * @return SQL type
     */
    @Override
    protected String getCreateColumnType(ColumnDefinition colDef) {
        String dataType = colDef.getDataType().toLowerCase(Locale.ROOT);
        if ("datetime3".equals(dataType)) {
            return "TIMESTAMP(3) WITH TIME ZONE";
        }
        if ("datetime".equals(dataType)) {
            return "TIMESTAMP WITH TIME ZONE";
        }
        return super.getCreateColumnType(colDef);
    }

    /**
     * PostgreSQL type mapping for ALTER TABLE ADD COLUMN (incremental sync of missing columns): the base class maps
     * datetime to DATETIME (MySQL syntax), PG needs TIMESTAMP.
     *
     * @param colDef column definition
     * @return SQL type
     */
    @Override
    protected String getColumnSqlType(ColumnDefinition colDef) {
        String dataType = colDef.getDataType().toLowerCase(Locale.ROOT);
        if ("datetime3".equals(dataType)) {
            return "TIMESTAMP(3) WITH TIME ZONE";
        }
        if ("datetime".equals(dataType)) {
            return "TIMESTAMP WITH TIME ZONE";
        }
        return super.getColumnSqlType(colDef);
    }
}
