/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.MySQLHandler;
import com.openjiuwen.runtime.foundation.db.PostgreSQLHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/user_console/shared_views.py.
 *
 * <p>Initializes the user-plane views and the read-only account during Manager startup. The Python
 * {@code __main__} entry point (create the views only, using {@code create_db_handler()}) is not ported; call
 * {@link #createViews(Connection, String, String)} instead.
 *
 * @since 2026-12-18
 */
@Component
public class SharedViews {
    /** Views the user-plane account may read. */
    static final List<String> VIEWS = List.of(
            "user_access_instance",
            "user_access_instance_grant",
            "user_access_agent_resource",
            "user_access_agent_definition",
            "user_access_instance_service_resource");

    private static final String DIALECT_MYSQL = "mysql";

    private static final String DIALECT_MARIADB = "mariadb";

    private static final String DIALECT_POSTGRESQL = "postgresql";

    private static final Set<String> MYSQL_FAMILY = Set.of(DIALECT_MYSQL, DIALECT_MARIADB);

    private static final String BEYOND_VIEWS = "User-plane account already has permissions beyond its shared views";

    private static final String INIT_FAILED =
            "User-plane DB initialization failed; check provisioning privileges and account credentials";

    private final Environment environment;

    /**
     * Creates the initializer.
     *
     * @param environment Spring environment ({@code WEB_SERVER_DB_USER} / {@code WEB_SERVER_DB_PASSWORD})
     */
    public SharedViews(Environment environment) {
        this.environment = environment;
    }

    /** SQLAlchemy {@code identifier_preparer.quote}; quoting every identifier is equivalent for both dialects. */
    private static String quote(String dialect, String identifier) {
        if (MYSQL_FAMILY.contains(dialect)) {
            return "`" + identifier.replace("`", "``") + "`";
        }
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static void execute(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            statement.execute();
        }
    }

    private static void createReader(Connection connection, String dialect, String database, String username,
            String password, String schemaArg) throws SQLException {
        if (MYSQL_FAMILY.contains(dialect)) {
            String host = "%";
            execute(connection, "CREATE USER IF NOT EXISTS ?@? IDENTIFIED BY ?", username, host, password);
            List<String> allowed = new ArrayList<>();
            allowed.add("GRANT USAGE ON *.* TO ");
            for (String view : VIEWS) {
                allowed.add("GRANT SELECT ON " + database + "." + view + " TO ");
            }
            try (PreparedStatement statement = connection.prepareStatement("SHOW GRANTS FOR ?@?")) {
                statement.setString(1, username);
                statement.setString(2, host);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        String grant = Objects.toString(rs.getString(1), "").replace("`", "").replace("\"", "");
                        boolean startsAllowed = allowed.stream().anyMatch(grant::startsWith);
                        if (!startsAllowed || grant.contains("WITH GRANT OPTION")) {
                            throw new IllegalArgumentException(BEYOND_VIEWS);
                        }
                    }
                }
            }
            for (String view : VIEWS) {
                execute(connection, "GRANT SELECT ON " + quote(dialect, database) + "." + quote(dialect, view)
                        + " TO ?@?", username, host);
            }
            return;
        }

        boolean roleExists = false;
        boolean privileged = false;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls "
                        + "FROM pg_roles WHERE rolname = ?")) {
            statement.setString(1, username);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    roleExists = true;
                    for (int i = 1; i <= 5; i++) {
                        privileged |= rs.getBoolean(i);
                    }
                    if (rs.next()) {
                        // SQLAlchemy one_or_none() raises MultipleResultsFound.
                        throw new SQLException("Multiple rows were found when one or none was required");
                    }
                }
            }
        }
        if (!roleExists) {
            String literal;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT quote_literal(CAST(? AS text))")) {
                statement.setString(1, password);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) {
                        throw new SQLException("No row was found when one was required");
                    }
                    literal = rs.getString(1);
                }
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quote(dialect, username) + " LOGIN PASSWORD " + literal);
            }
        } else if (privileged) {
            throw new IllegalArgumentException(
                    "User-plane account must not have PostgreSQL administrative privileges");
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_auth_members WHERE member = "
                        + "(SELECT oid FROM pg_roles WHERE rolname = ?)")) {
            statement.setString(1, username);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    throw new IllegalArgumentException("User-plane account must not inherit other database roles");
                }
            }
        }
        String schema = schemaArg == null || schemaArg.isEmpty() ? "public" : schemaArg;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT table_schema, table_name, privilege_type, is_grantable "
                        + "FROM information_schema.table_privileges WHERE grantee = ?")) {
            statement.setString(1, username);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    boolean isSharedView = schema.equals(rs.getString("table_schema"))
                            && VIEWS.contains(rs.getString("table_name"));
                    if (!isSharedView || !"SELECT".equals(rs.getString("privilege_type"))
                            || "YES".equals(rs.getString("is_grantable"))) {
                        throw new IllegalArgumentException(BEYOND_VIEWS);
                    }
                }
            }
        }
        execute(connection, "GRANT CONNECT ON DATABASE " + quote(dialect, database) + " TO "
                + quote(dialect, username));
        execute(connection, "GRANT USAGE ON SCHEMA " + quote(dialect, schema) + " TO " + quote(dialect, username));
        for (String view : VIEWS) {
            execute(connection, "GRANT SELECT ON " + quote(dialect, schema) + "." + quote(dialect, view) + " TO "
                    + quote(dialect, username));
        }
    }

    /** Python {@code getattr(handler, "user", None)}. */
    private static String handlerUser(DbHandler handler) {
        if (handler instanceof MySQLHandler mysql) {
            return mysql.getUser();
        }
        if (handler instanceof PostgreSQLHandler pg) {
            return pg.getParams().user();
        }
        return null;
    }

    /** Python {@code getattr(handler, "schema", None)}. */
    private static String handlerSchema(DbHandler handler) {
        if (handler instanceof PostgreSQLHandler pg) {
            return pg.getParams().schema();
        }
        return null;
    }

    /** Python {@code engine.url.database}: the database the handler connects to. */
    private static String currentDatabase(Connection connection, String dialect) throws SQLException {
        if (DIALECT_POSTGRESQL.equals(dialect)) {
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("SELECT current_database()")) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
        return connection.getCatalog();
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }

    /**
     * Completes shared access after the existing Manager tables have been created.
     *
     * @param handler manager DB handler
     * @throws IllegalArgumentException invalid account configuration, unsupported dialect, or an account with
     *     permissions beyond the shared views (Python {@code ValueError})
     * @throws IllegalStateException lock timeout or a database error (Python {@code RuntimeError}); database error
     *     details are not exposed
     */
    public void initializeUserAccess(DbHandler handler) {
        String username = Objects.toString(environment.getProperty("WEB_SERVER_DB_USER"), "");
        if (username.isEmpty()) {
            return;
        }
        String password = Objects.toString(environment.getProperty("WEB_SERVER_DB_PASSWORD"), "");
        String lowerName = username.toLowerCase(Locale.ROOT);
        boolean isDedicatedAccount = !"root".equals(lowerName) && !"postgres".equals(lowerName)
                && !username.equals(handlerUser(handler));
        if (!username.matches("[A-Za-z_][A-Za-z0-9_]{0,31}") || !isDedicatedAccount || password.isEmpty()) {
            throw new IllegalArgumentException("A separate user-plane account and password are required");
        }
        if (!(handler instanceof SQLAlchemyHandler sqlHandler)) {
            throw new IllegalArgumentException(
                    "User-plane database initialization requires MySQL/MariaDB or PostgreSQL");
        }
        DataSource engine = sqlHandler.getEngine();
        String schema = handlerSchema(handler);
        String dialect = sqlHandler.getDialectName();
        if (!MYSQL_FAMILY.contains(dialect) && !DIALECT_POSTGRESQL.equals(dialect)) {
            throw new IllegalArgumentException(
                    "User-plane database initialization requires MySQL/MariaDB or PostgreSQL");
        }
        try {
            String jdbcUrl;
            try (Connection connection = engine.getConnection()) {
                jdbcUrl = connection.getMetaData().getURL();
                String database = currentDatabase(connection, dialect);
                String lock = "user_access_" + sha256Hex(Objects.toString(database, "None") + "/" + username)
                        .substring(0, 40);
                boolean autoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    if (DIALECT_POSTGRESQL.equals(dialect)) {
                        execute(connection, "SELECT pg_advisory_xact_lock(hashtext(?))", lock);
                        createViews(connection, dialect, schema);
                        createReader(connection, dialect, database, username, password, schema);
                    } else {
                        Object acquired;
                        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 30)")) {
                            statement.setString(1, lock);
                            try (ResultSet rs = statement.executeQuery()) {
                                acquired = rs.next() ? rs.getObject(1) : null;
                            }
                        }
                        if (!(acquired instanceof Number n) || n.longValue() != 1L) {
                            throw new IllegalStateException(
                                    "Timed out waiting for user-plane database initialization");
                        }
                        try {
                            createViews(connection, dialect, schema);
                            createReader(connection, dialect, database, username, password, schema);
                        } finally {
                            execute(connection, "SELECT RELEASE_LOCK(?)", lock);
                        }
                    }
                    connection.commit();
                } catch (SQLException | RuntimeException exc) {
                    connection.rollback();
                    throw exc;
                } finally {
                    connection.setAutoCommit(autoCommit);
                }
            }
            // Verify the reader account can log in (Python: NullPool engine with the reader credentials).
            try (Connection reader = DriverManager.getConnection(jdbcUrl, username, password);
                    Statement statement = reader.createStatement()) {
                statement.execute("SELECT 1");
            }
        } catch (SQLException | DataAccessException exc) {
            // DDL failures must not expose password literals or connection parameters, so the cause is dropped
            // on purpose (Python: raise RuntimeError(...) from None).
            throw new IllegalStateException(INIT_FAILED);
        }
    }

    /**
     * Statements that publish the stable, explicitly enumerated projections (in execution order).
     *
     * @param dialect dialect name ({@code postgresql}, {@code mysql} or {@code mariadb})
     * @param schema schema prefix or null
     * @return {@code CREATE OR REPLACE VIEW} statements
     * @throws IllegalArgumentException for other dialects
     */
    public static List<String> createViewStatements(String dialect, String schema) {
        boolean mysqlFamily = MYSQL_FAMILY.contains(dialect);
        if (!DIALECT_POSTGRESQL.equals(dialect) && !mysqlFamily) {
            throw new IllegalArgumentException("User backend projections require PostgreSQL or MySQL/MariaDB");
        }
        String prefix = schema != null && !schema.isEmpty() ? quote(dialect, schema) + "." : "";
        String[][] views = {
            // Base table columns and the view's public columns are both named cluster_*.
            {"user_access_instance", "instance_info",
                "cluster_id, cluster_name, gateway_host AS gateway_http, gateway_host AS gateway_ws"},
            {"user_access_instance_grant", "instance_grant",
                "cluster_id, subject_type, subject_id, login_policy, enabled, expires_at"},
            // The user plane only needs the Agent template name to gate the entry list; template payloads and
            // identifiers other than the pair key stay inside Manager.
            {"user_access_agent_definition", "agent_definition",
                "agent_config_template_id, runtime_template_id, agent_name"},
            {"user_access_instance_service_resource", "instance_service_resource",
                "cluster_id, resource_id, ref_template_id, priority, match_expr, enabled, expires_at"},
        };
        List<String> statements = new ArrayList<>();
        for (String[] view : views) {
            String security = mysqlFamily ? "SQL SECURITY DEFINER " : "";
            statements.add("CREATE OR REPLACE " + security + "VIEW " + prefix + quote(dialect, view[0])
                    + " AS SELECT " + view[2] + " FROM " + prefix + quote(dialect, view[1]));
        }
        String agentSelect = "r.cluster_id, r.resource_id, r.resource_name, "
                + "r.match_expr, r.enabled, r.expires_at, r.ref_template_id, ";
        // PostgreSQL CREATE OR REPLACE VIEW requires existing columns to keep their names and order. Append new
        // columns at the end for both dialects so an already-deployed view can be replaced without a
        // drop/recreate.
        String security;
        if (mysqlFamily) {
            agentSelect += "CASE WHEN JSON_TYPE(JSON_EXTRACT(t.data, '$.upload_local_skill')) = 'BOOLEAN' "
                    + "AND JSON_UNQUOTE(JSON_EXTRACT(t.data, '$.upload_local_skill')) = 'true' "
                    + "THEN 1 ELSE 0 END AS upload_local_skill, "
                    + "CASE WHEN JSON_TYPE(JSON_EXTRACT(t.data, '$.allow_custom_connector')) = 'BOOLEAN' "
                    + "AND JSON_UNQUOTE(JSON_EXTRACT(t.data, '$.allow_custom_connector')) = 'true' "
                    + "THEN 1 ELSE 0 END AS allow_custom_connector, "
                    + "CASE WHEN JSON_TYPE(JSON_EXTRACT(t.data, '$.allow_skill_publish')) = 'BOOLEAN' "
                    + "AND JSON_UNQUOTE(JSON_EXTRACT(t.data, '$.allow_skill_publish')) = 'true' "
                    + "THEN 1 ELSE 0 END AS allow_skill_publish";
            security = "SQL SECURITY DEFINER ";
        } else {
            agentSelect += "COALESCE((CAST(t.data AS jsonb) -> 'upload_local_skill') = 'true'::jsonb, false) "
                    + "AS upload_local_skill, "
                    + "COALESCE((CAST(t.data AS jsonb) -> 'allow_custom_connector') = 'true'::jsonb, false) "
                    + "AS allow_custom_connector, "
                    + "COALESCE((CAST(t.data AS jsonb) -> 'allow_skill_publish') = 'true'::jsonb, false) "
                    + "AS allow_skill_publish";
            security = "";
        }
        statements.add("CREATE OR REPLACE " + security + "VIEW " + prefix
                + quote(dialect, "user_access_agent_resource") + " "
                + "AS SELECT " + agentSelect + " "
                + "FROM " + prefix + quote(dialect, "instance_agent_resource") + " r "
                + "LEFT JOIN " + prefix + quote(dialect, "agent_template") + " t "
                + "ON t.template_id = r.ref_template_id");
        return statements;
    }

    /**
     * Publishes the stable, explicitly enumerated projections on the given connection.
     *
     * @param connection JDBC connection (inside the caller's transaction)
     * @param dialect dialect name
     * @param schema schema prefix or null
     * @throws SQLException on database errors
     */
    public static void createViews(Connection connection, String dialect, String schema) throws SQLException {
        for (String sql : createViewStatements(dialect, schema)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }
    }
}
