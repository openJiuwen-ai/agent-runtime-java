/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import java.util.Locale;
import java.util.function.Function;

/**
 * The connection settings of the gateway main database, read from the environment the deployment template
 * injects (design D1).
 *
 * <p>The variables are the gateway's own: {@code GATEWAY_DB_TYPE}, {@code GATEWAY_DB_HOST},
 * {@code GATEWAY_DB_PORT}, {@code GATEWAY_DB_USER}, {@code GATEWAY_DB_PASSWORD}, {@code GATEWAY_DB_NAME} and
 * {@code GATEWAY_DB_PG_SCHEMA}. Supported types are MySQL (including MariaDB) and PostgreSQL; SQLite is a
 * personal-edition local engine and never reaches this class. An unusable setting fails the enterprise
 * startup instead of falling back to anything else.
 *
 * @param type the normalized database type: {@code mysql}, {@code postgresql}, or the raw value when neither
 * @param host the database host, blank when unset
 * @param port the database port, resolved per type; 0 for an unknown type
 * @param user the database user, resolved per type
 * @param password the database password, blank when unset
 * @param name the database name, blank when unset
 * @param schema the PostgreSQL schema, defaulting to {@code public}
 * @since 2026-12-22
 */
public record GatewayDbSettings(String type, String host, int port, String user, String password, String name,
        String schema) {

    /** Environment variable naming the database type. */
    public static final String TYPE_ENVIRONMENT = "GATEWAY_DB_TYPE";
    /** Environment variable naming the database host. */
    public static final String HOST_ENVIRONMENT = "GATEWAY_DB_HOST";
    /** Environment variable naming the database port. */
    public static final String PORT_ENVIRONMENT = "GATEWAY_DB_PORT";
    /** Environment variable naming the database user. */
    public static final String USER_ENVIRONMENT = "GATEWAY_DB_USER";
    /** Environment variable naming the database password. */
    public static final String PASSWORD_ENVIRONMENT = "GATEWAY_DB_PASSWORD";
    /** Environment variable naming the database name. */
    public static final String NAME_ENVIRONMENT = "GATEWAY_DB_NAME";
    /** Environment variable naming the PostgreSQL schema. */
    public static final String SCHEMA_ENVIRONMENT = "GATEWAY_DB_PG_SCHEMA";

    private static final int DEFAULT_MYSQL_PORT = 3306;
    private static final int DEFAULT_POSTGRESQL_PORT = 5432;

    /**
     * Reads the settings from a caller-supplied environment lookup.
     *
     * @param environment environment lookup, never null
     * @return the settings; unknown types are kept verbatim and make {@link #isUsable()} answer false
     */
    public static GatewayDbSettings fromEnvironment(Function<String, String> environment) {
        String rawType = text(environment.apply(TYPE_ENVIRONMENT));
        String type = rawType.toLowerCase(Locale.ROOT);
        boolean mysql = "mysql".equals(type) || "mariadb".equals(type);
        boolean postgresql = "postgresql".equals(type) || "postgres".equals(type) || "pg".equals(type);
        String host = text(environment.apply(HOST_ENVIRONMENT));
        String name = text(environment.apply(NAME_ENVIRONMENT));
        int port = mysql ? portOf(environment, DEFAULT_MYSQL_PORT)
                : postgresql ? portOf(environment, DEFAULT_POSTGRESQL_PORT) : 0;
        String user = text(environment.apply(USER_ENVIRONMENT));
        if (user.isEmpty()) {
            user = mysql ? "root" : postgresql ? "postgres" : "";
        }
        String password = text(environment.apply(PASSWORD_ENVIRONMENT));
        String schema = text(environment.apply(SCHEMA_ENVIRONMENT));
        if (schema.isEmpty() && postgresql) {
            schema = "public";
        }
        return new GatewayDbSettings(mysql ? "mysql" : postgresql ? "postgresql" : type, host, port, user, password,
                name, schema);
    }

    /**
     * Whether the settings can open a connection.
     *
     * @return true for a known type with a host and a database name
     */
    public boolean isUsable() {
        return ("mysql".equals(type) || "postgresql".equals(type)) && !host.isEmpty() && !name.isEmpty();
    }

    /**
     * The JDBC URL of the database.
     *
     * @return the URL; for PostgreSQL it pins the configured schema
     * @throws IllegalStateException when the type is unknown
     */
    public String jdbcUrl() {
        if ("mysql".equals(type)) {
            return "jdbc:mysql://" + host + ":" + port + "/" + name;
        }
        if ("postgresql".equals(type)) {
            return "jdbc:postgresql://" + host + ":" + port + "/" + name + "?currentSchema=" + schema;
        }
        throw new IllegalStateException("unsupported gateway database type: '" + type + "'");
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
