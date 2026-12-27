/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import java.nio.file.Path;
import java.nio.file.Paths;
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

    public static final String TYPE_ENVIRONMENT = "GATEWAY_DB_TYPE";
    public static final String HOST_ENVIRONMENT = "GATEWAY_DB_HOST";
    public static final String PORT_ENVIRONMENT = "GATEWAY_DB_PORT";
    public static final String USER_ENVIRONMENT = "GATEWAY_DB_USER";
    public static final String PASSWORD_ENVIRONMENT = "GATEWAY_DB_PASSWORD";
    public static final String NAME_ENVIRONMENT = "GATEWAY_DB_NAME";
    public static final String SCHEMA_ENVIRONMENT = "GATEWAY_DB_PG_SCHEMA";
    public static final String SQLITE_PATH_ENVIRONMENT = "GATEWAY_SQLITE_PATH";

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
        boolean isSqliteType = "sqlite".equals(type);
        String host = text(environment.apply(HOST_ENVIRONMENT));
        String name = text(environment.apply(NAME_ENVIRONMENT));
        int port = isMysql ? portOf(environment, DEFAULT_MYSQL_PORT)
                : isPostgresql ? portOf(environment, DEFAULT_POSTGRESQL_PORT) : 0;
        String user = text(environment.apply(USER_ENVIRONMENT));
        if (user.isEmpty()) {
            user = isMysql ? "root" : isPostgresql ? "postgres" : "";
        }
        String password = text(environment.apply(PASSWORD_ENVIRONMENT));
        String schema = text(environment.apply(SCHEMA_ENVIRONMENT));
        if (schema.isEmpty() && isPostgresql) {
            schema = "public";
        }
        Path sqlitePath = isSqliteType ? absoluteSqlitePath(environment.apply(SQLITE_PATH_ENVIRONMENT)) : null;
        String normalizedType = isMysql ? "mysql" : isPostgresql ? "postgresql" : isSqliteType ? "sqlite" : type;
        return new GatewayDbSettings(normalizedType, host, port, user, password, name, schema, sqlitePath);
    }

    public boolean isSqlite() {
        return "sqlite".equals(type);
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
