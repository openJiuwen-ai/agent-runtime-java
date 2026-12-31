/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * The connection settings of the gateway database.
 *
 * <p>Network databases use the gateway's host, port and credentials. Lite uses the same SQLite file as the
 * Python gateway, addressed by {@code GATEWAY_SQLITE_PATH}; it never requires a host, user or database name.
 * An unusable enterprise setting fails startup instead of silently falling back to another configuration.
 *
 * @param type the normalized database type
 * @param host the database host, blank for SQLite
 * @param port the database port, zero for SQLite
 * @param user the database user, blank for SQLite
 * @param password the database password, blank for SQLite
 * @param name the database name, blank for SQLite
 * @param schema the PostgreSQL schema
 * @param sqlitePath the absolute SQLite file, null for network databases
 * @since 2026-12-22
 */
public record GatewayDbSettings(String type, String host, int port, String user, String password, String name,
        String schema, Path sqlitePath) {

    /** The environment variable that names the database type: {@code mysql}, {@code postgresql} or {@code sqlite}. */
    public static final String TYPE_ENVIRONMENT = "GATEWAY_DB_TYPE";

    /** The environment variable that names the database host; it is not read for SQLite. */
    public static final String HOST_ENVIRONMENT = "GATEWAY_DB_HOST";

    /** The environment variable that names the database port; it is not read for SQLite. */
    public static final String PORT_ENVIRONMENT = "GATEWAY_DB_PORT";

    /** The environment variable that names the database user; it is not read for SQLite. */
    public static final String USER_ENVIRONMENT = "GATEWAY_DB_USER";

    /** The environment variable that names the database password; it is not read for SQLite. */
    public static final String PASSWORD_ENVIRONMENT = "GATEWAY_DB_PASSWORD";

    /** The environment variable that names the database; it is not read for SQLite. */
    public static final String NAME_ENVIRONMENT = "GATEWAY_DB_NAME";

    /** The environment variable that names the PostgreSQL schema; it is not read for the other types. */
    public static final String SCHEMA_ENVIRONMENT = "GATEWAY_DB_PG_SCHEMA";

    /** The environment variable that names the SQLite file; it is not read for network databases. */
    public static final String SQLITE_PATH_ENVIRONMENT = "GATEWAY_SQLITE_PATH";

    /** Environment variable that names the database type of the checkpoint store; it overrides the gateway type. */
    public static final String CHECKPOINT_TYPE_ENVIRONMENT = "CHECKPOINT_DB_TYPE";

    /** Environment variable naming the PostgreSQL schema of the checkpoint store. */
    public static final String CHECKPOINT_SCHEMA_ENVIRONMENT = "GATEWAY_PG_SCHEMA";

    /** Database name the checkpoint store uses when the deployment names none. */
    public static final String DEFAULT_DATABASE_NAME = "openjiuwen_gateway";

    private static final int DEFAULT_MYSQL_PORT = 3306;
    private static final int DEFAULT_POSTGRESQL_PORT = 5432;

    /**
     * Reads the settings without resolving an absent SQLite file relative to an unrelated process directory.
     *
     * @param environment the source of the environment variables
     * @return the settings as the environment names them
     */
    public static GatewayDbSettings fromEnvironment(Function<String, String> environment) {
        String rawType = text(environment.apply(TYPE_ENVIRONMENT));
        String type = rawType.toLowerCase(Locale.ROOT);
        boolean isMysql = "mysql".equals(type) || "mariadb".equals(type);
        boolean isPostgresql = "postgresql".equals(type) || "postgres".equals(type) || "pg".equals(type);
        String user = text(environment.apply(USER_ENVIRONMENT));
        if (user.isEmpty()) {
            user = isMysql ? "root" : isPostgresql ? "postgres" : "";
        }
        String schema = text(environment.apply(SCHEMA_ENVIRONMENT));
        if (schema.isEmpty() && isPostgresql) {
            schema = "public";
        }
        boolean isSqliteType = "sqlite".equals(type);
        Path sqlitePath = isSqliteType ? absoluteSqlitePath(environment.apply(SQLITE_PATH_ENVIRONMENT)) : null;
        String normalizedType = isMysql ? "mysql" : isPostgresql ? "postgresql" : isSqliteType ? "sqlite" : type;
        String host = text(environment.apply(HOST_ENVIRONMENT));
        String name = text(environment.apply(NAME_ENVIRONMENT));
        int port = isMysql ? portOf(environment, DEFAULT_MYSQL_PORT)
                : isPostgresql ? portOf(environment, DEFAULT_POSTGRESQL_PORT) : 0;
        String password = text(environment.apply(PASSWORD_ENVIRONMENT));
        return new GatewayDbSettings(normalizedType, host, port, user, password, name, schema, sqlitePath);
    }

    /**
     * Tells whether the settings describe a SQLite database, which needs neither a host nor credentials.
     *
     * @return whether the database type is {@code sqlite}
     */
    public boolean isSqlite() {
        return "sqlite".equals(type);
    }

    /**
     * Reads the settings of the checkpoint store. They follow the gateway settings, with the three variables
     * Python's enterprise checkpointer reads on its own: {@code CHECKPOINT_DB_TYPE} overrides the database type,
     * {@code GATEWAY_PG_SCHEMA} overrides the PostgreSQL schema, and the database name defaults to
     * {@link #DEFAULT_DATABASE_NAME}.
     *
     * @param environment environment lookup, never null
     * @return the settings
     */
    public static GatewayDbSettings forCheckpoints(Function<String, String> environment) {
        String checkpointType = text(environment.apply(CHECKPOINT_TYPE_ENVIRONMENT));
        if (checkpointType.isEmpty()) {
            checkpointType = text(environment.apply(TYPE_ENVIRONMENT));
        }
        String resolvedType = checkpointType;
        Function<String, String> checkpointEnvironment = name -> {
            if (TYPE_ENVIRONMENT.equals(name)) {
                return resolvedType;
            }
            if (NAME_ENVIRONMENT.equals(name)) {
                String nameValue = text(environment.apply(NAME_ENVIRONMENT));
                return nameValue.isEmpty() ? DEFAULT_DATABASE_NAME : nameValue;
            }
            if (SCHEMA_ENVIRONMENT.equals(name)) {
                String checkpointSchema = text(environment.apply(CHECKPOINT_SCHEMA_ENVIRONMENT));
                return checkpointSchema.isEmpty() ? environment.apply(SCHEMA_ENVIRONMENT) : checkpointSchema;
            }
            return environment.apply(name);
        };
        return fromEnvironment(checkpointEnvironment);
    }

    /**
     * A Lite path must be absolute and must not select an in-memory/private database.
     *
     * @return whether the settings name a usable database
     */
    public boolean isUsable() {
        if (isSqlite()) {
            return sqlitePath != null && sqlitePath.isAbsolute();
        }
        return ("mysql".equals(type) || "postgresql".equals(type)) && !host.isEmpty() && !name.isEmpty();
    }

    /**
     * Builds the JDBC URL of the database. A usable SQLite setting addresses the file; a network database
     * setting addresses its host, port and name.
     *
     * @return the JDBC URL of the database
     * @throws IllegalStateException when the database type is neither SQLite, MySQL nor PostgreSQL
     */
    public String jdbcUrl() {
        if (isSqlite() && isUsable()) {
            return "jdbc:sqlite:" + sqlitePath.toAbsolutePath().normalize();
        }
        if ("mysql".equals(type)) {
            return "jdbc:mysql://" + host + ":" + port + "/" + name;
        }
        if ("postgresql".equals(type)) {
            return "jdbc:postgresql://" + host + ":" + port + "/" + name + "?currentSchema=" + schema;
        }
        throw new IllegalStateException("unsupported gateway database type: '" + type + "'");
    }

    @Override
    public String toString() {
        if (isSqlite()) {
            return "GatewayDbSettings[type=sqlite, sqlitePath=" + sqlitePath + "]";
        }
        return "GatewayDbSettings[type=" + type + ", host=" + host + ", port=" + port + ", name=" + name
                + ", schema=" + schema + "]";
    }

    /**
     * Reports whether the deployment names a database with any of its variables, whichever type it is.
     *
     * @param environment environment lookup, never null
     * @return whether any database variable is set
     */
    public static boolean namesDatabase(Function<String, String> environment) {
        for (String name : List.of(TYPE_ENVIRONMENT, CHECKPOINT_TYPE_ENVIRONMENT, HOST_ENVIRONMENT,
                NAME_ENVIRONMENT, SQLITE_PATH_ENVIRONMENT)) {
            if (!text(environment.apply(name)).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static Path absoluteSqlitePath(String raw) {
        String value = text(raw);
        if (value.isEmpty() || ":memory:".equals(value)) {
            return null;
        }
        try {
            return Paths.get(value).toAbsolutePath().normalize();
        } catch (RuntimeException invalidPath) {
            return null;
        }
    }

    private static int portOf(Function<String, String> environment, int fallback) {
        String raw = text(environment.apply(PORT_ENVIRONMENT));
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }
}
