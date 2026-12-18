/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

/**
 * Port of foundation/security/link_material_store.py.
 *
 * <p>Deployment-only material access in the existing {@code link_binding_state} table. Application
 * ORM models intentionally omit {@code certificate_materials}; SQL access to this module requires
 * the deployment credential. No database URL or material is included in exceptions, string forms,
 * API projections or diagnostics.
 *
 * <p>SQLAlchemy engines become JDBC {@link DataSource}s; DDL and reflection use JDBC metadata with the
 * same table, column names and types (TEXT, LONGTEXT on MySQL).
 *
 * @since 2026-12-18
 */
@Component
public class LinkMaterialStore {
    /** Table name. */
    public static final String TABLE_NAME = "link_binding_state";

    /** Nullable columns added in place to an existing table (name to logical type). */
    public static final Map<String, String> MIGRATABLE_COLUMNS = migratable();

    private static final Set<String> TEXT_TYPES = Set.of("TEXT", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT", "CLOB",
            "CHARACTER LARGE OBJECT", "NCLOB");
    private static final Set<Integer> INTEGER_TYPES = Set.of(Types.INTEGER, Types.BIGINT, Types.SMALLINT,
            Types.TINYINT);
    private static final List<String> PUBLIC_STATE_COLUMNS = List.of("mtls_deployment_id", "mtls_binding_id",
            "mtls_binding_epoch", "material_epoch", "material_schema_version", "local_cert_fingerprint", "status");

    private final Clock clock;

    /**
     * Creates the store on the UTC system clock.
     */
    public LinkMaterialStore() {
        this(Clock.systemUTC());
    }

    /**
     * Creates the store with an explicit clock (tests).
     *
     * @param clock clock used for {@code updated_at}/{@code created_at}
     */
    public LinkMaterialStore(Clock clock) {
        this.clock = clock;
    }

    private static Map<String, String> migratable() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("data", "json");
        out.put("material_schema_version", "integer");
        out.put("material_epoch", "integer");
        out.put("certificate_materials", "longtext");
        return java.util.Collections.unmodifiableMap(out);
    }

    /**
     * Rejects stale, revoked, or silently replaced current binding state.
     *
     * @param row current {@code link_binding_state} row, or {@code null} when none exists
     * @param identity identity of the installed profile
     * @param certFingerprint fingerprint of the local certificate
     * @throws LinkProfileError when the state cannot be accepted
     */
    public static void assertBindingStateCompatible(Map<String, Object> row, MTLSDeploymentIdentity identity,
            String certFingerprint) {
        if (row == null) {
            return;
        }
        Object rawEpoch = row.get("mtls_binding_epoch");
        long previousEpoch = PyCompat.truthy(rawEpoch) ? ((Number) rawEpoch).longValue() : 0L;
        if (identity.mtlsBindingEpoch() < previousEpoch) {
            throw new LinkProfileError("deployment profile epoch is older than persisted mTLS binding state");
        }
        boolean changed = !"active".equals(row.get("status"))
                || !(PyCompat.eq(row.get("mtls_deployment_id"), identity.mtlsDeploymentId())
                && PyCompat.eq(row.get("mtls_binding_id"), identity.mtlsBindingId())
                && PyCompat.eq(row.get("local_cert_fingerprint"), certFingerprint));
        if (identity.mtlsBindingEpoch() == previousEpoch && changed) {
            throw new LinkProfileError("changed or revoked mTLS binding state requires a newer binding epoch");
        }
    }

    /**
     * Full deployment projection; deliberately not registered as a business table definition.
     *
     * @return columns in DDL order
     */
    public static List<LinkBindingColumn> definition() {
        List<LinkBindingColumn> columns = new ArrayList<>(List.of(
                new LinkBindingColumn("service_role", "string", 32, true, false, false),
                new LinkBindingColumn("mtls_deployment_id", "string", 64, false, false, true),
                new LinkBindingColumn("mtls_binding_id", "string", 64, false, false, true),
                new LinkBindingColumn("protocol_version", "string", 32, false, false, false),
                new LinkBindingColumn("mtls_binding_epoch", "integer", 0, false, false, false),
                new LinkBindingColumn("local_cert_pem", "text", 0, false, false, false),
                new LinkBindingColumn("local_cert_fingerprint", "string", 128, false, false, false),
                new LinkBindingColumn("private_key_ref", "string", 512, false, false, false),
                new LinkBindingColumn("peer_trust_bundle_pem", "text", 0, false, false, false),
                new LinkBindingColumn("agentserver_secret_ref", "string", 253, false, true, false),
                new LinkBindingColumn("status", "string", 32, false, false, false),
                new LinkBindingColumn("created_at", "datetime", 0, false, false, false),
                new LinkBindingColumn("updated_at", "datetime", 0, false, false, false)));
        for (Map.Entry<String, String> entry : MIGRATABLE_COLUMNS.entrySet()) {
            columns.add(new LinkBindingColumn(entry.getKey(), entry.getValue(), 0, false, true, false));
        }
        return columns;
    }

    /**
     * Creates the table (projection) if missing, without any migration.
     *
     * @param dataSource database
     * @param columns columns to create
     * @throws SQLException on database errors
     */
    static void createTable(DataSource dataSource, List<LinkBindingColumn> columns) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            Dialect dialect = Dialect.of(connection);
            StringBuilder ddl = new StringBuilder("CREATE TABLE ").append(TABLE_NAME).append(" (\n");
            List<String> parts = new ArrayList<>();
            List<String> primary = new ArrayList<>();
            for (LinkBindingColumn column : columns) {
                parts.add("\t" + column.name() + " " + sqlType(column.kind(), column.length(), dialect)
                        + (column.nullable() ? "" : " NOT NULL"));
                if (column.primaryKey()) {
                    primary.add(column.name());
                }
            }
            if (!primary.isEmpty()) {
                parts.add("\tPRIMARY KEY (" + String.join(", ", primary) + ")");
            }
            for (LinkBindingColumn column : columns) {
                if (column.unique()) {
                    parts.add("\tUNIQUE (" + column.name() + ")");
                }
            }
            ddl.append(String.join(", \n", parts)).append("\n)");
            try (Statement statement = connection.createStatement()) {
                // Identifiers and types are code constants, never customer SQL input.
                statement.execute(ddl.toString());
            }
        }
    }

    private static String sqlType(String kind, int length, Dialect dialect) {
        switch (kind) {
            case "string":
                return "VARCHAR(" + length + ")";
            case "integer":
                return "INTEGER";
            case "text":
                return dialect == Dialect.H2 ? "CHARACTER LARGE OBJECT" : "TEXT";
            case "longtext":
                if (dialect == Dialect.MYSQL) {
                    return "LONGTEXT";
                }
                return dialect == Dialect.H2 ? "CHARACTER LARGE OBJECT" : "TEXT";
            case "datetime":
                if (dialect == Dialect.POSTGRESQL) {
                    return "TIMESTAMP WITHOUT TIME ZONE";
                }
                return dialect == Dialect.MYSQL || dialect == Dialect.SQLITE ? "DATETIME" : "TIMESTAMP";
            case "json":
                return "JSON";
            default:
                throw new IllegalArgumentException("unknown column kind " + kind);
        }
    }

    /**
     * Adds nullable columns to OUR table only; never globally migrates business tables.
     *
     * <p>DDL is a separate phase (MySQL implicitly commits). Concurrent DDL errors are accepted only
     * when a fresh inspection proves the desired compatible schema.
     *
     * @param dataSource database
     * @return actual column names (lower case)
     * @throws LinkProfileError when the schema cannot be made compatible
     * @throws SQLException on database errors during inspection
     */
    public Set<String> migrate(DataSource dataSource) throws SQLException {
        List<LinkBindingColumn> table = definition();
        try {
            if (!hasTable(dataSource)) {
                createTable(dataSource, table);
            }
        } catch (SQLException exc) {
            if (!hasTable(dataSource)) {
                // Python raises "from None": the driver message may contain connection details.
                throw new LinkProfileError("mTLS table initialization failed");
            }
        }
        for (Map.Entry<String, String> entry : MIGRATABLE_COLUMNS.entrySet()) {
            String name = entry.getKey();
            if (!columns(dataSource).containsKey(name)) {
                try (Connection connection = dataSource.getConnection();
                        Statement statement = connection.createStatement()) {
                    String sqlType = sqlType(entry.getValue(), 0, Dialect.of(connection));
                    // Identifiers/types are code constants, never customer SQL input.
                    statement.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN " + name + " " + sqlType + " NULL");
                } catch (SQLException exc) {
                    if (!columns(dataSource).containsKey(name)) {
                        throw new LinkProfileError("mTLS schema migration failed; database unchanged or needs retry");
                    }
                }
            }
        }
        Map<String, ColumnInfo> actual = columns(dataSource);
        for (LinkBindingColumn column : table) {
            if (!"agentserver_secret_ref".equals(column.name()) && !actual.containsKey(column.name())) {
                throw new LinkProfileError("incompatible existing mTLS schema; explicit migration required");
            }
        }
        if (!TEXT_TYPES.contains(actual.get("certificate_materials").typeName)) {
            throw new LinkProfileError("certificate_materials requires TEXT capacity; refusing incompatible schema");
        }
        for (String name : List.of("material_epoch", "material_schema_version")) {
            if (!INTEGER_TYPES.contains(actual.get(name).dataType)) {
                throw new LinkProfileError("incompatible certificate version columns");
            }
        }
        return actual.keySet();
    }

    /**
     * Public (non-private) column values of one role.
     *
     * @param bundle validated bundle
     * @param role role
     * @return column values
     */
    public Map<String, Object> publicValues(Map<String, Object> bundle, String role) {
        Map<String, Object> summary = LinkCertificateBundle.validateBundle(bundle);
        Map<String, Object> files = PyCompat.asMap(PyCompat.asMap(bundle.get("materials")).get(role));
        Map<String, Object> roleSummary = PyCompat.asMap(PyCompat.asMap(summary.get("roles")).get(role));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("service_role", role);
        values.put("mtls_deployment_id", bundle.get("mtls_deployment_id"));
        values.put("mtls_binding_id", bundle.get("mtls_binding_id"));
        values.put("protocol_version", "0.0.1");
        values.put("mtls_binding_epoch", bundle.get("mtls_binding_epoch"));
        values.put("local_cert_pem", files.get("tls.crt"));
        values.put("local_cert_fingerprint", roleSummary.get("fingerprint"));
        values.put("private_key_ref", "/etc/jiuwenswarm/link-mtls/" + role + "/tls.key");
        values.put("peer_trust_bundle_pem", files.get("ca.crt"));
        values.put("status", "active");
        values.put("material_schema_version", 1L);
        values.put("material_epoch", bundle.get("mtls_binding_epoch"));
        values.put("updated_at", LocalDateTime.now(clock.withZone(java.time.ZoneOffset.UTC)));
        return values;
    }

    /**
     * Reads the authoritative bundle from a Gateway row (Python {@code _read_bundle}).
     *
     * @param row database row
     * @param endpoints required endpoints, or {@code null}
     * @param sans required SANs, or {@code null}
     * @return bundle
     * @throws LinkProfileError when the row is revoked, incomplete or inconsistent
     */
    static Map<String, Object> readBundle(Map<String, Object> row, Map<String, ?> endpoints,
            Map<String, ? extends Collection<String>> sans) {
        if (!"active".equals(row.get("status"))) {
            throw new LinkProfileError("persisted binding is revoked; ordinary deploy cannot reactivate it");
        }
        if (!PyCompat.eq(row.get("material_schema_version"), 1) || !PyCompat.truthy(row.get("certificate_materials"))) {
            throw new LinkProfileError("existing mTLS binding has no recoverable bundle; restore the authoritative "
                    + "database state");
        }
        Map<String, Object> bundle;
        try {
            Map<String, Object> envelope =
                    PyCompat.asMap(PyCompat.loads(String.valueOf(row.get("certificate_materials"))));
            if (PyCompat.truthy(envelope.get("operation"))) {
                throw new LinkProfileError("unfinished certificate operation; use explicit resume");
            }
            bundle = PyCompat.asMap(PyCompat.item(envelope, "current"));
        } catch (LinkProfileError exc) {
            throw exc;
        } catch (IOException | RuntimeException exc) {
            // Mirrors Python "except Exception ... from None": never echo the stored payload.
            throw new LinkProfileError("invalid persisted certificate envelope");
        }
        Map<String, Object> summary = LinkCertificateBundle.validateBundle(bundle, null, endpoints, sans);
        Map<String, Object> gateway = PyCompat.asMap(PyCompat.asMap(summary.get("roles")).get("gateway"));
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("mtls_binding_epoch", bundle.get("mtls_binding_epoch"));
        expected.put("material_epoch", bundle.get("mtls_binding_epoch"));
        expected.put("mtls_binding_id", bundle.get("mtls_binding_id"));
        expected.put("mtls_deployment_id", bundle.get("mtls_deployment_id"));
        expected.put("local_cert_fingerprint", gateway.get("fingerprint"));
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            if (!PyCompat.eq(row.get(entry.getKey()), entry.getValue())) {
                throw new LinkProfileError("persisted binding and certificate version disagree");
            }
        }
        return bundle;
    }

    /**
     * Commits first, then returns material for Secret installation. Never rotates.
     *
     * @param dataSource Gateway database
     * @param endpoints managed endpoints
     * @param sans required SANs, or {@code null}
     * @param existingSecret whether role Secrets already exist in the namespace
     * @return bundle and whether it was reused from the database
     * @throws LinkProfileError when the stored state is not usable
     * @throws SQLException on database errors
     */
    public Ensured ensure(DataSource dataSource, Map<String, String> endpoints, Map<String, List<String>> sans,
            boolean existingSecret) throws SQLException {
        Set<String> table = migrate(dataSource);
        List<Map<String, Object>> rows = selectAll(dataSource);
        if (!rows.isEmpty()) {
            if (rows.size() != 1 || !"gateway".equals(rows.get(0).get("service_role"))) {
                throw new LinkProfileError("database does not describe exactly one logical Gateway binding");
            }
            return new Ensured(readBundle(rows.get(0), endpoints, sans), true);
        }
        if (existingSecret) {
            throw new LinkProfileError("existing Secret has no authoritative database binding; refusing replacement");
        }
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle(UUID.randomUUID().toString(), endpoints, sans);
        Map<String, Object> values = publicValues(bundle, "gateway");
        values.put("created_at", values.get("updated_at"));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("current", bundle);
        values.put("certificate_materials", PyJson.dumps(envelope, true));
        if (table.contains("agentserver_secret_ref")) {
            values.put("agentserver_secret_ref", "");
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                insert(connection, values);
                connection.commit();
            } catch (SQLException exc) {
                connection.rollback();
                if (!isIntegrityError(exc)) {
                    throw exc;
                }
                // The losing installer discards its random candidate and reads the winner.
                Optional<Map<String, Object>> row = selectRole(dataSource, "gateway", null, false);
                if (row.isEmpty()) {
                    throw new LinkProfileError("concurrent binding initialization conflict; retry");
                }
                return new Ensured(readBundle(row.get(), endpoints, sans), true);
            }
        }
        return new Ensured(bundle, false);
    }

    /**
     * Deployment-owned public state only. A mismatch is NOT authorization to rotate.
     *
     * @param dataSource Runtime database
     * @param bundle authoritative bundle
     * @param secretName AgentServer Secret name
     * @throws LinkProfileError when the Runtime row conflicts or holds private material
     * @throws SQLException on database errors
     */
    public void syncRuntime(DataSource dataSource, Map<String, Object> bundle, String secretName) throws SQLException {
        Set<String> table = migrate(dataSource);
        Map<String, Object> values = publicValues(bundle, "runtime");
        if (table.contains("agentserver_secret_ref")) {
            values.put("agentserver_secret_ref", secretName);
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Optional<Map<String, Object>> row = selectRole(connection, "runtime", null, true);
                if (row.isPresent()) {
                    for (String key : List.of("mtls_deployment_id", "mtls_binding_id", "mtls_binding_epoch",
                            "local_cert_fingerprint", "status")) {
                        if (!PyCompat.eq(row.get().get(key), values.get(key))) {
                            throw new LinkProfileError(
                                    "Runtime binding conflicts; explicit coordinated operation required");
                        }
                    }
                    if (row.get().get("certificate_materials") != null) {
                        throw new LinkProfileError("Runtime database must not contain all-role private material");
                    }
                    update(connection, "runtime", values);
                } else {
                    Map<String, Object> created = new LinkedHashMap<>(values);
                    created.put("created_at", values.get("updated_at"));
                    insert(connection, created);
                }
                connection.commit();
            } catch (SQLException | RuntimeException exc) {
                connection.rollback();
                throw exc;
            }
        }
    }

    /**
     * Startup gate using ONLY public columns, never selecting private material. Managed records can
     * only advance through deployment operations.
     *
     * @param db the service database; empty when the service handler is not a supported SQL database
     * @param serviceRole role row to check
     * @param identity identity of the installed profile
     * @param fingerprint local certificate fingerprint
     * @param required whether a database-managed state is mandatory
     * @return whether the database manages this binding
     * @throws LinkProfileError when the profile is not the database-authorized binding
     * @throws SQLException on database errors
     */
    public boolean assertManagedState(Optional<DataSource> db, String serviceRole,
            MTLSDeploymentIdentity identity, String fingerprint, boolean required) throws SQLException {
        if (db.isEmpty()) {
            if (required) {
                throw new LinkProfileError("database-managed profile requires a supported persistent database");
            }
            return false;
        }
        DataSource dataSource = db.get();
        if (!columns(dataSource).containsKey("material_epoch")) {
            if (required) {
                throw new LinkProfileError("database-managed profile has no authorized database state");
            }
            return false;
        }
        Optional<Map<String, Object>> row = selectRole(dataSource, serviceRole, PUBLIC_STATE_COLUMNS, false);
        if (row.isEmpty() || row.get().get("material_epoch") == null) {
            if (required) {
                throw new LinkProfileError("database-managed profile has no authorized database state");
            }
            return false;
        }
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("mtls_deployment_id", identity.mtlsDeploymentId());
        expected.put("mtls_binding_id", identity.mtlsBindingId());
        expected.put("mtls_binding_epoch", identity.mtlsBindingEpoch());
        expected.put("material_epoch", identity.mtlsBindingEpoch());
        expected.put("material_schema_version", 1);
        expected.put("local_cert_fingerprint", fingerprint);
        expected.put("status", "active");
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            if (!PyCompat.eq(row.get().get(entry.getKey()), entry.getValue())) {
                throw new LinkProfileError("profile is not the database-authorized binding; service cannot advance "
                        + "or reactivate it");
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- JDBC helpers

    /**
     * Whether {@code link_binding_state} exists.
     *
     * @param dataSource database
     * @return existence
     * @throws SQLException on database errors
     */
    static boolean hasTable(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return tableName(connection).isPresent();
        }
    }

    private static Optional<String> tableName(Connection connection) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        for (String candidate : List.of(TABLE_NAME, TABLE_NAME.toUpperCase(Locale.ROOT))) {
            try (ResultSet tables = meta.getTables(connection.getCatalog(), schemaOf(connection), candidate, null)) {
                if (tables.next()) {
                    return Optional.of(tables.getString("TABLE_NAME"));
                }
            }
        }
        return Optional.empty();
    }

    private static String schemaOf(Connection connection) {
        try {
            return connection.getSchema();
        } catch (SQLException | AbstractMethodError exc) {
            return null;
        }
    }

    /**
     * Column metadata of {@code link_binding_state} keyed by lower-case name.
     *
     * @param dataSource database
     * @return columns (empty when the table does not exist)
     * @throws SQLException on database errors
     */
    static Map<String, ColumnInfo> columns(DataSource dataSource) throws SQLException {
        Map<String, ColumnInfo> out = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            Optional<String> name = tableName(connection);
            if (name.isEmpty()) {
                return out;
            }
            DatabaseMetaData meta = connection.getMetaData();
            try (ResultSet columns = meta.getColumns(connection.getCatalog(), schemaOf(connection), name.get(), "%")) {
                while (columns.next()) {
                    String column = columns.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                    String typeName = String.valueOf(columns.getString("TYPE_NAME")).toUpperCase(Locale.ROOT);
                    int paren = typeName.indexOf('(');
                    if (paren > 0) {
                        typeName = typeName.substring(0, paren).trim();
                    }
                    out.put(column, new ColumnInfo(typeName, columns.getInt("DATA_TYPE")));
                }
            }
        }
        return out;
    }

    /**
     * All rows of {@code link_binding_state}.
     *
     * @param dataSource database
     * @return rows with case-insensitive keys
     * @throws SQLException on database errors
     */
    static List<Map<String, Object>> selectAll(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + TABLE_NAME)) {
            return mapRows(statement);
        }
    }

    private static Optional<Map<String, Object>> selectRole(DataSource dataSource, String role, List<String> names,
            boolean forUpdate) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return selectRole(connection, role, names, forUpdate);
        }
    }

    private static Optional<Map<String, Object>> selectRole(Connection connection, String role, List<String> names,
            boolean forUpdate) throws SQLException {
        String projection = names == null ? "*" : String.join(", ", names);
        String sql = "SELECT " + projection + " FROM " + TABLE_NAME + " WHERE service_role = ?";
        if (forUpdate && Dialect.of(connection) != Dialect.SQLITE) {
            sql = sql + " FOR UPDATE";
        }
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, role);
            List<Map<String, Object>> rows = mapRows(statement);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
        }
    }

    private static List<Map<String, Object>> mapRows(PreparedStatement statement) throws SQLException {
        ColumnMapRowMapper mapper = new ColumnMapRowMapper();
        List<Map<String, Object>> rows = new ArrayList<>();
        try (ResultSet results = statement.executeQuery()) {
            int index = 0;
            while (results.next()) {
                rows.add(mapper.mapRow(results, index++));
            }
        }
        return rows;
    }

    private static void insert(Connection connection, Map<String, Object> values) throws SQLException {
        List<String> names = new ArrayList<>(values.keySet());
        String placeholders = String.join(", ", java.util.Collections.nCopies(names.size(), "?"));
        String sql = "INSERT INTO " + TABLE_NAME + " (" + String.join(", ", names) + ") VALUES (" + placeholders + ")";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, names, values, 1);
            statement.executeUpdate();
        }
    }

    private static void update(Connection connection, String role, Map<String, Object> values) throws SQLException {
        List<String> names = new ArrayList<>(values.keySet());
        List<String> sets = new ArrayList<>();
        for (String name : names) {
            sets.add(name + " = ?");
        }
        String sql = "UPDATE " + TABLE_NAME + " SET " + String.join(", ", sets) + " WHERE service_role = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int next = bind(statement, names, values, 1);
            statement.setString(next, role);
            statement.executeUpdate();
        }
    }

    private static int bind(PreparedStatement statement, List<String> names, Map<String, Object> values, int start)
            throws SQLException {
        int index = start;
        for (String name : names) {
            Object value = values.get(name);
            if (value instanceof LocalDateTime) {
                statement.setTimestamp(index, Timestamp.valueOf((LocalDateTime) value));
            } else if (value == null) {
                statement.setNull(index, Types.NULL);
            } else {
                statement.setObject(index, value);
            }
            index++;
        }
        return index;
    }

    private static boolean isIntegrityError(SQLException exc) {
        for (Throwable cause = exc; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLIntegrityConstraintViolationException) {
                return true;
            }
            if (cause instanceof SQLException) {
                SQLException sql = (SQLException) cause;
                String state = sql.getSQLState();
                if (state != null && state.startsWith("23")) {
                    return true;
                }
                // SQLite reports SQLITE_CONSTRAINT (19), possibly as an extended result code.
                if ("org.sqlite.SQLiteException".equals(sql.getClass().getName())
                        && (sql.getErrorCode() & 0xff) == 19) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Result of {@link #ensure}: the bundle and whether it was read from the database.
     *
     * @param bundle authoritative bundle
     * @param reused {@code true} when the database already held the binding
     */
    public record Ensured(Map<String, Object> bundle, boolean reused) {
    }

    /** Reflected column type. */
    static final class ColumnInfo {
        private final String typeName;
        private final int dataType;

        ColumnInfo(String typeName, int dataType) {
            this.typeName = typeName;
            this.dataType = dataType;
        }
    }

    /** Database dialects with distinct DDL. */
    enum Dialect {
        MYSQL, POSTGRESQL, SQLITE, H2, OTHER;

        static Dialect of(Connection connection) throws SQLException {
            String product = connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            if (product.contains("mysql") || product.contains("mariadb")) {
                return MYSQL;
            }
            if (product.contains("postgres")) {
                return POSTGRESQL;
            }
            if (product.contains("sqlite")) {
                return SQLITE;
            }
            if (product.contains("h2")) {
                return H2;
            }
            return OTHER;
        }
    }
}
