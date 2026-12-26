/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.lang.reflect.Array;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.Temporal;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Port of foundation/db/sqlalchemy_handler.py {@code SQLAlchemyHandler} (SQL base implementation).
 *
 * <p>The SQLAlchemy async engine is replaced by a JDBC {@link DataSource} (HikariCP, or a single connection for
 * in-memory SQLite) plus Spring {@link JdbcTemplate}. SQL semantics follow the Python implementation:
 * <ul>
 *   <li>DDL: {@link #initTable} creates the table when missing ({@code CREATE TABLE} with the same column types
 *   SQLAlchemy compiles per dialect), idempotently adds declared-but-missing nullable columns
 *   ({@code ALTER TABLE ... ADD COLUMN}) and missing indexes, and treats concurrent-creator races of several
 *   replicas (MySQL 1050/1061, PostgreSQL 42P07/42710/23505) as success.</li>
 *   <li>DML: filters are equality / {@code IS NULL} / {@code IN}; JSON columns are stored as Python
 *   {@code json.dumps} text and parsed on read; {@code None} for a non-JSON column on create means "not given"
 *   (column default or NULL), for a JSON column it stores JSON {@code null}; update supports
 *   {@link ColumnIncrement}; ordering and pagination as in Python.</li>
 *   <li>Unregistered tables are reflected on read paths only (never for writes).</li>
 * </ul>
 *
 * <p>Transactions: the high-level CRUD methods use {@link JdbcTemplate}, so they join an ambient Spring
 * transaction. Callers that need several writes in one transaction (Python: {@code session_factory} plus
 * {@link #getTable}) wrap them in {@link #inTransaction} and may combine CRUD calls with their own SQL on
 * {@link #getJdbcTemplate()}; {@link #toDbValue} and {@link #getRowMapper} keep raw SQL on the same value
 * conventions.
 *
 * @since 2026-12-18
 */
public class SQLAlchemyHandler implements DbHandler {
    /**
     * init_table race error numbers (several replicas starting at once). MySQL: 1050=ER_TABLE_EXISTS_ERROR,
     * 1061=ER_DUP_KEYNAME.
     */
    private static final Set<Integer> RACE_ERRNOS = Set.of(1050, 1061);

    /**
     * PostgreSQL race SQLSTATEs (a concurrent CREATE TABLE may report any of these, all the same benign race):
     * 42P07=duplicate_table (table or index exists; PG treats indexes as relations), 42710=duplicate_object (the
     * implicit composite type of the table clashes: "type xxx already exists"), 23505=unique_violation (creating a
     * table implicitly inserts a same-named composite type into pg_type and hits the unique index
     * pg_type_typname_nsp_index).
     */
    private static final Set<String> RACE_SQLSTATES = Set.of("42P07", "23505", "42710");

    private static final Logger LOG = LoggerFactory.getLogger(SQLAlchemyHandler.class);
    private static final String DIALECT_SQLITE = "sqlite";
    private static final String DIALECT_MYSQL = "mysql";
    private static final String DIALECT_POSTGRESQL = "postgresql";
    private static final String DIALECT_H2 = "h2";
    private static final int MILLIS_PER_SECOND = 1000;
    private static final String SQLITE_BUSY_TIMEOUT_MS = "5000";
    private static final Set<String> INTEGER_TYPES = Set.of("integer", "int", "bigint");

    /** JDBC URL of the database. */
    protected final String databaseUrl;

    /** Driver connect arguments (JDBC connection properties; {@code command_timeout} is handled specially). */
    protected final Map<String, Object> connectArgs;

    private final DataSource externalDataSource;
    private final String externalDialect;
    private final UnaryOperator<String> env;
    private final Map<String, TableDefinition> tableModels = new ConcurrentHashMap<>();

    /** Models from reflection self-healing of unregistered tables: read paths only, never writes/registration. */
    private final Map<String, TableDefinition> reflectedModels = new ConcurrentHashMap<>();

    private volatile DataSource engine;
    private volatile boolean ownsEngine;
    private volatile JdbcTemplate jdbcTemplate;
    private volatile TransactionTemplate transactionTemplate;

    /**
     * Creates a handler for a JDBC URL.
     *
     * @param databaseUrl JDBC URL ({@code jdbc:sqlite:...}, {@code jdbc:mysql://...}, {@code jdbc:postgresql://...},
     *     {@code jdbc:h2:...})
     */
    public SQLAlchemyHandler(String databaseUrl) {
        this(databaseUrl, null);
    }

    /**
     * Creates a handler for a JDBC URL with driver connect arguments.
     *
     * @param databaseUrl JDBC URL
     * @param connectArgs JDBC connection properties (user, password, driver options); may be null
     */
    public SQLAlchemyHandler(String databaseUrl, Map<String, Object> connectArgs) {
        this(databaseUrl, connectArgs, System::getenv);
    }

    /**
     * Creates a handler for a JDBC URL with an explicit environment lookup (pool options).
     *
     * @param databaseUrl JDBC URL
     * @param connectArgs JDBC connection properties; may be null
     * @param env environment lookup for the RUNTIME_DB_POOL_* / DB_* options
     */
    public SQLAlchemyHandler(String databaseUrl, Map<String, Object> connectArgs, UnaryOperator<String> env) {
        this.databaseUrl = Objects.requireNonNull(databaseUrl, "databaseUrl");
        this.connectArgs = connectArgs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(connectArgs);
        this.externalDataSource = null;
        this.externalDialect = null;
        this.env = env;
        LOG.debug("SQLAlchemyHandler created");
    }

    /**
     * Creates a handler on an existing (externally managed) data source, e.g. a Spring Boot pool.
     *
     * @param dataSource data source; not closed by {@link #disconnect()}
     * @param dialectName dialect name: sqlite, mysql, postgresql or h2
     */
    public SQLAlchemyHandler(DataSource dataSource, String dialectName) {
        this.databaseUrl = "";
        this.connectArgs = new LinkedHashMap<>();
        this.externalDataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.externalDialect = Objects.requireNonNull(dialectName, "dialectName").toLowerCase(Locale.ROOT);
        this.env = System::getenv;
        LOG.debug("SQLAlchemyHandler created");
    }

    /**
     * Whether the table was registered through {@link #initTable} (used by tests and similar callers).
     *
     * @param tableName table name
     * @return true when registered
     */
    public boolean isTableRegistered(String tableName) {
        return tableModels.containsKey(tableName);
    }

    // ------------------------------------------------------------------ connection

    @Override
    public void connect() {
        LOG.info("Connecting to database");
        if (externalDataSource != null) {
            engine = externalDataSource;
            ownsEngine = false;
            buildTemplates(null);
            LOG.info("Database connected (external data source)");
            return;
        }
        String backend = backendName();
        Map<String, Object> args = new LinkedHashMap<>(connectArgs);
        if (DIALECT_MYSQL.equals(backend)) {
            // The MySQL driver has no connect timeout by default, so a connect hangs forever on a network black
            // hole; an explicit caller value wins (setdefault).
            args.putIfAbsent("connectTimeout", EngineOptions.getConnectTimeout(env) * MILLIS_PER_SECOND);
        } else if (isPostgresqlDriver()) {
            // PostgreSQL: connect timeout and per-statement timeout are tightened to the MySQL fallback; an
            // explicit caller value wins (setdefault).
            args.putIfAbsent("connectTimeout", EngineOptions.getConnectTimeout(env));
            args.putIfAbsent("command_timeout", EngineOptions.getCommandTimeout(env));
        } else if (DIALECT_SQLITE.equals(backend)) {
            // Python's sqlite3 driver waits 5 seconds on a locked database by default.
            args.putIfAbsent("busy_timeout", SQLITE_BUSY_TIMEOUT_MS);
        } else {
            LOG.debug("No driver-specific connect defaults for backend {}", backend);
        }
        Object commandTimeout = args.remove("command_timeout");
        Map<String, Object> engineKwargs = EngineOptions.buildAsyncEngineKwargs(args, false, env);
        Properties props = new Properties();
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            if (entry.getValue() != null) {
                props.setProperty(entry.getKey(), String.valueOf(entry.getValue()));
            }
        }
        if (DIALECT_SQLITE.equals(backend) && isSqliteMemory()) {
            // An in-memory SQLite database lives in one connection (SQLAlchemy selects StaticPool); the
            // QueuePool-only options do not apply.
            engineKwargs.remove("pool_size");
            engineKwargs.remove("max_overflow");
            engineKwargs.remove("pool_timeout");
            SingleConnectionDataSource single = new SingleConnectionDataSource(databaseUrl, true);
            single.setConnectionProperties(props);
            engine = single;
        } else {
            engine = createPool(props, engineKwargs);
        }
        ownsEngine = true;
        buildTemplates(commandTimeout);
        LOG.info("Database connected (pool_size={} max_overflow={} pool_timeout={})",
                engineKwargs.getOrDefault("pool_size", "default"),
                engineKwargs.getOrDefault("max_overflow", "default"),
                engineKwargs.getOrDefault("pool_timeout", "default"));
    }

    private HikariDataSource createPool(Properties props, Map<String, Object> engineKwargs) {
        int poolSize = (Integer) engineKwargs.get("pool_size");
        int maxOverflow = (Integer) engineKwargs.get("max_overflow");
        int poolTimeout = (Integer) engineKwargs.get("pool_timeout");
        int recycle = (Integer) engineKwargs.get("pool_recycle");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(databaseUrl);
        config.setDataSourceProperties(props);
        config.setMinimumIdle(poolSize);
        config.setMaximumPoolSize(poolSize + maxOverflow);
        config.setConnectionTimeout((long) poolTimeout * MILLIS_PER_SECOND);
        config.setMaxLifetime((long) recycle * MILLIS_PER_SECOND);
        config.setPoolName("openjiuwen-db-" + backendName());
        // SQLAlchemy engines connect lazily: do not fail construction when the database is not reachable yet.
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    private void buildTemplates(Object commandTimeout) {
        JdbcTemplate template = new JdbcTemplate(engine);
        if (commandTimeout != null) {
            template.setQueryTimeout(Integer.parseInt(String.valueOf(commandTimeout).strip()));
        }
        jdbcTemplate = template;
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(engine));
    }

    @Override
    public void disconnect() {
        LOG.info("Disconnecting from database");
        DataSource current = engine;
        if (current != null && ownsEngine) {
            if (current instanceof HikariDataSource) {
                ((HikariDataSource) current).close();
            } else if (current instanceof SingleConnectionDataSource) {
                ((SingleConnectionDataSource) current).destroy();
            } else {
                LOG.debug("Data source {} needs no explicit close", current.getClass().getName());
            }
        }
        LOG.info("Database disconnected");
    }

    /**
     * Returns the JDBC data source (Python: the SQLAlchemy AsyncEngine).
     *
     * @return data source
     * @throws IllegalStateException before {@link #connect()}
     */
    public DataSource getEngine() {
        DataSource current = engine;
        if (current == null) {
            throw new IllegalStateException("Database not connected");
        }
        return current;
    }

    /**
     * Returns the JDBC template bound to the engine.
     *
     * @return JDBC template
     * @throws IllegalStateException before {@link #connect()}
     */
    public JdbcTemplate getJdbcTemplate() {
        JdbcTemplate current = jdbcTemplate;
        if (current == null) {
            throw new IllegalStateException("Database not connected");
        }
        return current;
    }

    /**
     * Returns the transaction template (Python: {@code session_factory} used with {@code session.begin()}).
     *
     * @return transaction template
     * @throws IllegalStateException before {@link #connect()}
     */
    public TransactionTemplate getTransactionTemplate() {
        TransactionTemplate current = transactionTemplate;
        if (current == null) {
            throw new IllegalStateException("Database not connected");
        }
        return current;
    }

    /**
     * Runs a callback in one database transaction; CRUD methods of this handler called inside join it.
     *
     * @param callback transactional work
     * @param <T> result type
     * @return the callback result
     */
    public <T> T inTransaction(TransactionCallback<T> callback) {
        return getTransactionTemplate().execute(callback);
    }

    /**
     * Returns the registered table definition for transactional operations.
     *
     * <p>The high-level CRUD methods own their statements; applications that need several writes in one
     * transaction can use this definition together with {@link #inTransaction}.
     *
     * @param tableName table name
     * @return registered definition
     * @throws IllegalArgumentException when the table was not initialised
     */
    public TableDefinition getTable(String tableName) {
        TableDefinition model = tableModels.get(tableName);
        if (model == null) {
            throw new IllegalArgumentException("Table " + tableName + " not initialized");
        }
        return model;
    }

    // ------------------------------------------------------------------ dialect

    /**
     * Name of the active dialect: {@code sqlite}, {@code mysql} (also MariaDB), {@code postgresql} (also
     * GaussDB/openGauss), {@code h2}, or the JDBC sub-protocol otherwise.
     *
     * @return dialect name
     */
    public String getDialectName() {
        if (externalDialect != null) {
            return externalDialect;
        }
        return backendName();
    }

    private String backendName() {
        String url = databaseUrl.toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:sqlite:")) {
            return DIALECT_SQLITE;
        }
        if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")) {
            return DIALECT_MYSQL;
        }
        if (url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:opengauss:")
                || url.startsWith("jdbc:gaussdb:")) {
            return DIALECT_POSTGRESQL;
        }
        if (url.startsWith("jdbc:h2:")) {
            return DIALECT_H2;
        }
        String[] parts = url.split(":", 3);
        return parts.length > 1 ? parts[1] : url;
    }

    /** Python {@code database_url.get_driver_name() == "asyncpg"}: the PostgreSQL driver proper. */
    private boolean isPostgresqlDriver() {
        return databaseUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:");
    }

    private boolean isSqliteMemory() {
        String rest = databaseUrl.substring("jdbc:sqlite:".length());
        int query = rest.indexOf('?');
        String path = query >= 0 ? rest.substring(0, query) : rest;
        return path.isEmpty() || ":memory:".equals(path);
    }

    /**
     * Quotes a SQL identifier for the active dialect (MySQL/MariaDB backticks, double quotes otherwise).
     *
     * @param identifier identifier
     * @return quoted identifier
     */
    public String quoteIdentifier(String identifier) {
        if (DIALECT_MYSQL.equals(getDialectName())) {
            return "`" + identifier.replace("`", "``") + "`";
        }
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    // ------------------------------------------------------------------ DDL types

    /**
     * Column type used by {@code CREATE TABLE} (Python {@code _get_sqlalchemy_type} compiled for the dialect).
     *
     * @param colDef column definition
     * @return SQL type
     */
    protected String getCreateColumnType(ColumnDefinition colDef) {
        String key = colDef.getDataType().toLowerCase(Locale.ROOT);
        String dialect = getDialectName();
        boolean mysql = DIALECT_MYSQL.equals(dialect);
        switch (key) {
            case "mediumtext":
            case "longtext":
                // Large text family: MySQL MEDIUMTEXT/LONGTEXT (16MB / 4GB); other dialects use unbounded TEXT.
                if (mysql) {
                    return "longtext".equals(key) ? "LONGTEXT" : "MEDIUMTEXT";
                }
                return adapt("TEXT");
            case "datetime3":
                if (mysql) {
                    return "DATETIME(3)";
                }
                return genericDateTime();
            case "integer":
            case "int":
                return "INTEGER";
            case "bigint":
                // SQLite requires the exact INTEGER PRIMARY KEY spelling for rowid autoincrement; other databases
                // use the BIGINT contract.
                return DIALECT_SQLITE.equals(dialect) ? "INTEGER" : "BIGINT";
            case "text":
                return adapt("TEXT");
            case "datetime":
                return genericDateTime();
            case "json":
                return adapt("JSON");
            case "boolean":
            case "bool":
                return mysql ? "BOOL" : "BOOLEAN";
            case "float":
            case "decimal":
            case "number":
            case "real":
                return "FLOAT";
            case "double":
                // Generic Double (mysql DOUBLE, pg DOUBLE PRECISION): a bare FLOAT is 32-bit on MySQL and would
                // lose precision for timestamps.
                return DIALECT_POSTGRESQL.equals(dialect) || DIALECT_H2.equals(dialect) ? "DOUBLE PRECISION"
                        : "DOUBLE";
            default:
                return stringType(colDef);
        }
    }

    private String stringType(ColumnDefinition colDef) {
        Optional<Integer> length = colDef.getLength().filter(l -> l > 0);
        if (length.isPresent()) {
            return "VARCHAR(" + length.get() + ")";
        }
        if (DIALECT_MYSQL.equals(getDialectName())) {
            // SQLAlchemy raises CompileError for a length-less VARCHAR on MySQL.
            throw new IllegalStateException("VARCHAR requires a length on dialect mysql");
        }
        return adapt("VARCHAR");
    }

    private String genericDateTime() {
        String dialect = getDialectName();
        if (DIALECT_POSTGRESQL.equals(dialect)) {
            return "TIMESTAMP WITHOUT TIME ZONE";
        }
        if (DIALECT_H2.equals(dialect)) {
            return "TIMESTAMP";
        }
        return "DATETIME";
    }

    /** H2 (tests only) has no TEXT/JSON/DATETIME types with the needed semantics; map them to equivalents. */
    private String adapt(String sqlType) {
        if (!DIALECT_H2.equals(getDialectName())) {
            return sqlType;
        }
        switch (sqlType) {
            case "TEXT":
            case "MEDIUMTEXT":
            case "LONGTEXT":
            case "JSON":
            case "VARCHAR":
                return "CHARACTER VARYING";
            case "DATETIME":
                return "TIMESTAMP";
            case "DATETIME(3)":
                return "TIMESTAMP(3)";
            default:
                return sqlType;
        }
    }

    /**
     * Column type used by {@code ALTER TABLE ... ADD COLUMN} (Python {@code _get_column_sql_type}).
     *
     * @param colDef column definition
     * @return SQL type
     */
    protected String getColumnSqlType(ColumnDefinition colDef) {
        String dataType = colDef.getDataType().toLowerCase(Locale.ROOT);
        boolean mysql = DIALECT_MYSQL.equals(getDialectName());
        switch (dataType) {
            case "integer":
            case "int":
                return "INTEGER";
            case "bigint":
                return "BIGINT";
            case "string":
            case "str":
                return colDef.getLength().filter(l -> l > 0).map(l -> "VARCHAR(" + l + ")").orElse(adapt("VARCHAR"));
            case "mediumtext":
            case "longtext":
                if (mysql) {
                    return "longtext".equals(dataType) ? "LONGTEXT" : "MEDIUMTEXT";
                }
                return adapt("TEXT");
            case "text":
                return adapt("TEXT");
            case "datetime":
                return adapt("DATETIME");
            case "datetime3":
                return mysql ? "DATETIME(3)" : adapt("DATETIME");
            case "json":
                return adapt("JSON");
            case "boolean":
            case "bool":
                return "BOOLEAN";
            case "double":
                // MySQL treats DOUBLE PRECISION as a synonym of DOUBLE; PG/SQLite support it natively.
                return "DOUBLE PRECISION";
            case "float":
            case "decimal":
            case "number":
            case "real":
                return "FLOAT";
            default:
                return adapt("VARCHAR");
        }
    }

    /**
     * Python {@code _format_default_value}: renders a default as a SQL literal.
     *
     * @param value default value
     * @return SQL literal
     */
    static String formatDefaultValue(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? "1" : "0";
        }
        if (value instanceof Number) {
            return String.valueOf(value);
        }
        if (value instanceof Temporal || value instanceof Date) {
            return "'" + DbValues.pyIsoformat(DbValues.toUtcLocalDateTime(value), ' ') + "'";
        }
        if (value instanceof Map || value instanceof Collection) {
            return "'" + JsonColumnCodec.dumps(value).replace("'", "''") + "'";
        }
        return "'" + String.valueOf(value).replace("'", "''") + "'";
    }

    private String buildAddColumnSql(String tableName, ColumnDefinition colDef) {
        if (colDef.isPrimaryKey() || colDef.isUnique() || colDef.isAutoincrement()) {
            throw new IllegalStateException(
                    "Cannot auto-migrate constrained column " + tableName + "." + colDef.getName());
        }
        Optional<Object> defaultValue = colDef.resolveDefault();
        if (!colDef.isNullable() && defaultValue.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot auto-migrate non-null column without default: " + tableName + "." + colDef.getName());
        }
        StringBuilder columnSql = new StringBuilder();
        columnSql.append(quoteIdentifier(colDef.getName())).append(' ').append(getColumnSqlType(colDef));
        if (!colDef.isNullable()) {
            columnSql.append(" NOT NULL");
        }
        defaultValue.ifPresent(v -> columnSql.append(" DEFAULT ").append(formatDefaultValue(v)));
        return "ALTER TABLE " + quoteIdentifier(tableName) + " ADD COLUMN " + columnSql;
    }

    private Optional<ColumnDefinition> autoincrementColumn(TableDefinition tableDef) {
        List<ColumnDefinition> pk = new ArrayList<>();
        for (ColumnDefinition col : tableDef.columns()) {
            if (col.isPrimaryKey()) {
                pk.add(col);
            }
        }
        if (pk.size() == 1 && pk.get(0).isAutoincrement()
                && INTEGER_TYPES.contains(pk.get(0).getDataType().toLowerCase(Locale.ROOT))) {
            return Optional.of(pk.get(0));
        }
        return Optional.empty();
    }

    private String buildCreateTableSql(TableDefinition tableDef) {
        Optional<ColumnDefinition> auto = autoincrementColumn(tableDef);
        String dialect = getDialectName();
        List<String> parts = new ArrayList<>();
        List<String> pk = new ArrayList<>();
        List<String> uniques = new ArrayList<>();
        for (ColumnDefinition col : tableDef.columns()) {
            boolean isAuto = auto.isPresent() && auto.get() == col;
            String type = getCreateColumnType(col);
            if (isAuto && DIALECT_POSTGRESQL.equals(dialect)) {
                type = "bigint".equalsIgnoreCase(col.getDataType()) ? "BIGSERIAL" : "SERIAL";
            } else if (isAuto && DIALECT_H2.equals(dialect)) {
                type = type + " GENERATED BY DEFAULT AS IDENTITY";
            } else {
                LOG.trace("Column {} uses type {}", col.getName(), type);
            }
            StringBuilder spec = new StringBuilder(quoteIdentifier(col.getName())).append(' ').append(type);
            if (!col.isNullable()) {
                spec.append(" NOT NULL");
            }
            if (isAuto && DIALECT_MYSQL.equals(dialect)) {
                spec.append(" AUTO_INCREMENT");
            }
            parts.add(spec.toString());
            if (col.isPrimaryKey()) {
                pk.add(quoteIdentifier(col.getName()));
            }
            if (col.isUnique()) {
                uniques.add("UNIQUE (" + quoteIdentifier(col.getName()) + ")");
            }
        }
        if (!pk.isEmpty()) {
            parts.add("PRIMARY KEY (" + String.join(", ", pk) + ")");
        }
        parts.addAll(uniques);
        return "CREATE TABLE " + quoteIdentifier(tableDef.tableName()) + " (\n\t" + String.join(", \n\t", parts)
                + "\n)";
    }

    // ------------------------------------------------------------------ inspection

    private String metadataCatalog(Connection con) throws SQLException {
        return DIALECT_MYSQL.equals(getDialectName()) ? con.getCatalog() : null;
    }

    private String metadataSchema(Connection con) throws SQLException {
        String dialect = getDialectName();
        return DIALECT_POSTGRESQL.equals(dialect) || DIALECT_H2.equals(dialect) ? con.getSchema() : null;
    }

    private boolean hasTable(Connection con, String tableName) throws SQLException {
        DatabaseMetaData meta = con.getMetaData();
        try (ResultSet rs = meta.getTables(metadataCatalog(con), metadataSchema(con), tableName, null)) {
            while (rs.next()) {
                if (tableName.equals(rs.getString("TABLE_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private Map<String, Map<String, Object>> columnMetadata(Connection con, String tableName) throws SQLException {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        DatabaseMetaData meta = con.getMetaData();
        try (ResultSet rs = meta.getColumns(metadataCatalog(con), metadataSchema(con), tableName, null)) {
            while (rs.next()) {
                if (!tableName.equals(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                Map<String, Object> col = new LinkedHashMap<>();
                col.put("name", rs.getString("COLUMN_NAME"));
                col.put("type", rs.getString("TYPE_NAME"));
                col.put("nullable", rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls);
                out.put(rs.getString("COLUMN_NAME"), col);
            }
        }
        return out;
    }

    private List<String> primaryKeyMetadata(Connection con, String tableName, Set<String> pkNames)
            throws SQLException {
        TreeMap<Integer, String> ordered = new TreeMap<>();
        DatabaseMetaData meta = con.getMetaData();
        try (ResultSet rs = meta.getPrimaryKeys(metadataCatalog(con), metadataSchema(con), tableName)) {
            while (rs.next()) {
                if (!tableName.equals(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                ordered.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
                String pkName = rs.getString("PK_NAME");
                if (pkName != null) {
                    pkNames.add(pkName);
                }
            }
        }
        return new ArrayList<>(ordered.values());
    }

    private List<Map<String, Object>> indexMetadata(Connection con, String tableName) throws SQLException {
        Set<String> pkNames = new HashSet<>();
        primaryKeyMetadata(con, tableName, pkNames);
        Map<String, TreeMap<Integer, String>> columnsByIndex = new LinkedHashMap<>();
        Map<String, Boolean> uniqueByIndex = new LinkedHashMap<>();
        DatabaseMetaData meta = con.getMetaData();
        try (ResultSet rs = meta.getIndexInfo(metadataCatalog(con), metadataSchema(con), tableName, false, false)) {
            while (rs.next()) {
                String name = rs.getString("INDEX_NAME");
                if (name == null || !tableName.equals(rs.getString("TABLE_NAME")) || isImplicitIndex(name, pkNames)) {
                    continue;
                }
                columnsByIndex.computeIfAbsent(name, k -> new TreeMap<>())
                        .put(rs.getInt("ORDINAL_POSITION"), rs.getString("COLUMN_NAME"));
                uniqueByIndex.put(name, !rs.getBoolean("NON_UNIQUE"));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, TreeMap<Integer, String>> entry : columnsByIndex.entrySet()) {
            Map<String, Object> index = new LinkedHashMap<>();
            index.put("name", entry.getKey());
            index.put("column_names", new ArrayList<>(entry.getValue().values()));
            index.put("unique", uniqueByIndex.get(entry.getKey()));
            out.add(index);
        }
        return out;
    }

    /**
     * SQLAlchemy's inspector excludes primary key indexes and SQLite auto-indexes from {@code get_indexes}.
     */
    private boolean isImplicitIndex(String name, Set<String> pkNames) {
        if (pkNames.contains(name) || name.startsWith("sqlite_autoindex_")) {
            return true;
        }
        return DIALECT_H2.equals(getDialectName()) && name.startsWith("PRIMARY_KEY_");
    }

    /**
     * Whether a table exists in the database (Python {@code inspect(conn).has_table}).
     *
     * @param tableName table name
     * @return true when the table exists
     */
    public boolean hasTable(String tableName) {
        Boolean exists = getJdbcTemplate().execute((ConnectionCallback<Boolean>) con -> hasTable(con, tableName));
        return Boolean.TRUE.equals(exists);
    }

    /**
     * Column names of a table as present in the database (Python {@code inspector.get_columns}).
     *
     * @param tableName table name
     * @return column names in database order
     */
    public List<String> inspectColumnNames(String tableName) {
        Map<String, Map<String, Object>> cols = getJdbcTemplate().execute(
                (ConnectionCallback<Map<String, Map<String, Object>>>) con -> columnMetadata(con, tableName));
        return cols == null ? List.of() : new ArrayList<>(cols.keySet());
    }

    /**
     * Indexes of a table (Python {@code inspector.get_indexes}): maps with {@code name}, {@code column_names}
     * and {@code unique}; primary key indexes and SQLite auto-indexes are excluded.
     *
     * @param tableName table name
     * @return index descriptions
     */
    public List<Map<String, Object>> inspectIndexes(String tableName) {
        List<Map<String, Object>> indexes = getJdbcTemplate().execute(
                (ConnectionCallback<List<Map<String, Object>>>) con -> indexMetadata(con, tableName));
        return indexes == null ? List.of() : indexes;
    }

    // ------------------------------------------------------------------ init_table

    private void syncMissingColumns(Connection con, TableDefinition tableDef) throws SQLException {
        if (!hasTable(con, tableDef.tableName())) {
            return;
        }
        Set<String> existing = columnMetadata(con, tableDef.tableName()).keySet();
        for (ColumnDefinition colDef : tableDef.columns()) {
            if (existing.contains(colDef.getName())) {
                continue;
            }
            String alterSql = buildAddColumnSql(tableDef.tableName(), colDef);
            try (Statement stmt = con.createStatement()) {
                stmt.execute(alterSql);
            }
            LOG.info("Added missing column during table init: table={}, column={}", tableDef.tableName(),
                    colDef.getName());
        }
    }

    private String buildIndexName(String tableName, IndexDefinition idxDef) {
        if (idxDef.name() != null && !idxDef.name().isEmpty()) {
            return idxDef.name();
        }
        return "ix_" + tableName + "_" + String.join("_", idxDef.columns());
    }

    /** Creates missing indexes; an equivalent index under another name is not created again. */
    private void createTableIndexes(Connection con, TableDefinition tableDef) throws SQLException {
        List<Map<String, Object>> inspected = indexMetadata(con, tableDef.tableName());
        Set<String> existingNames = new HashSet<>();
        Set<List<Object>> existingSignatures = new HashSet<>();
        for (Map<String, Object> idx : inspected) {
            existingNames.add((String) idx.get("name"));
            existingSignatures.add(List.of(idx.get("column_names"), Boolean.TRUE.equals(idx.get("unique"))));
        }
        for (IndexDefinition idxDef : tableDef.indexes()) {
            String idxName = buildIndexName(tableDef.tableName(), idxDef);
            List<Object> signature = List.of(new ArrayList<>(idxDef.columns()), idxDef.unique());
            if (existingNames.contains(idxName) || existingSignatures.contains(signature)) {
                continue;
            }
            List<String> quoted = new ArrayList<>();
            for (String col : idxDef.columns()) {
                if (tableDef.getColumn(col).isEmpty()) {
                    // Python table.c[col] raises KeyError for an undeclared column.
                    throw new IllegalArgumentException("Index " + idxName + " references unknown column " + col);
                }
                quoted.add(quoteIdentifier(col));
            }
            String sql = "CREATE " + (idxDef.unique() ? "UNIQUE " : "") + "INDEX " + quoteIdentifier(idxName)
                    + " ON " + quoteIdentifier(tableDef.tableName()) + " (" + String.join(", ", quoted) + ")";
            try (Statement stmt = con.createStatement()) {
                stmt.execute(sql);
            }
            LOG.debug("Created index during table init: table={}, index={}", tableDef.tableName(), idxName);
            existingNames.add(idxName);
            existingSignatures.add(signature);
        }
    }

    private void createTableIfMissing(Connection con, TableDefinition tableDef, String createSql)
            throws SQLException {
        if (hasTable(con, tableDef.tableName())) {
            return;
        }
        try (Statement stmt = con.createStatement()) {
            stmt.execute(createSql);
        }
    }

    /**
     * Initialises a table and idempotently adds declared indexes that do not exist yet.
     *
     * @param tableDef table definition
     */
    @Override
    public void initTable(TableDefinition tableDef) {
        LOG.debug("Initializing table: table_name={}", tableDef.tableName());
        String createSql = buildCreateTableSql(tableDef);
        tableModels.put(tableDef.tableName(), tableDef);
        reflectedModels.remove(tableDef.tableName());

        // Several replicas starting at once race on create/indexes (another replica may have just created the same
        // table/index). MySQL 1050 = table exists, 1061 = duplicate index name; PG 42P07/42710/23505. Another
        // replica succeeding is equivalent to this one succeeding: idempotent, not a startup failure.
        try {
            inTransaction(status -> getJdbcTemplate().execute((ConnectionCallback<Void>) con -> {
                createTableIfMissing(con, tableDef, createSql);
                // Existing tables: idempotently add nullable columns new in the TableDefinition (reserve /
                // timestamps ...).
                syncMissingColumns(con, tableDef);
                createTableIndexes(con, tableDef);
                return null;
            }));
        } catch (DataAccessException exc) {
            SQLException orig = findSqlException(exc);
            if (orig == null) {
                throw exc;
            }
            String dialect = getDialectName();
            String sqlstate = orig.getSQLState();
            int errno = orig.getErrorCode();
            boolean raced = (DIALECT_POSTGRESQL.equals(dialect) && RACE_SQLSTATES.contains(sqlstate))
                    || (DIALECT_MYSQL.equals(dialect) && RACE_ERRNOS.contains(errno))
                    || (sqlstate != null && RACE_SQLSTATES.contains(sqlstate));
            if (!raced) {
                throw exc;
            }
            LOG.warn("init_table raced with concurrent creator (table={}, errno={} sqlstate={}), "
                    + "treated as idempotent", tableDef.tableName(), errno, sqlstate);
        }
        LOG.debug("Table initialized: table_name={}", tableDef.tableName());
    }

    private static SQLException findSqlException(Throwable exc) {
        Throwable cur = exc;
        SQLException found = null;
        while (cur != null) {
            if (cur instanceof SQLException) {
                found = (SQLException) cur;
                break;
            }
            cur = cur.getCause();
        }
        return found;
    }

    // ------------------------------------------------------------------ model resolution

    /**
     * Self-healing for unregistered tables: reflect the structure from the database into a queryable model.
     *
     * <p>Enterprise cross-repository consumers (e.g. agentserver reading new gateway tables such as
     * react_template) depend on the storage stack versions pinned by each service; tables missing from an old
     * registry are reflected on demand instead of rejecting the query. A reflection failure is still treated as
     * "not initialised". Tables without a primary key cannot be mapped (SQLAlchemy automap skips them).
     */
    private Optional<TableDefinition> reflectUnregisteredModel(String tableName) {
        try {
            Optional<TableDefinition> reflected = getJdbcTemplate().execute(
                    (ConnectionCallback<Optional<TableDefinition>>) con -> {
                Map<String, Map<String, Object>> cols = columnMetadata(con, tableName);
                if (cols.isEmpty()) {
                    return Optional.empty();
                }
                List<String> pk = primaryKeyMetadata(con, tableName, new HashSet<>());
                if (pk.isEmpty()) {
                    return Optional.empty();
                }
                List<ColumnDefinition> defs = new ArrayList<>();
                for (Map<String, Object> col : cols.values()) {
                    String name = (String) col.get("name");
                    defs.add(ColumnDefinition.of(name, reflectedDataType((String) col.get("type")))
                            .primaryKey(pk.contains(name))
                            .nullable(Boolean.TRUE.equals(col.get("nullable"))));
                }
                return Optional.of(new TableDefinition(tableName, defs));
            });
            if (reflected == null || reflected.isEmpty()) {
                return Optional.empty();
            }
            TableDefinition model = reflected.get();
            // Not stored in tableModels: write paths (create/update/delete) and isTableRegistered depend on the
            // registry; a reflected model lacks the TableDefinition defaults/audit logic and mixing it in would
            // silently open writes to unregistered tables.
            reflectedModels.put(tableName, model);
            LOG.info("[foundation] unregistered table reflected: table={}", tableName);
            return Optional.of(model);
        } catch (DataAccessException exc) {
            LOG.warn("[foundation] table reflection failed: table={}", tableName, exc);
            return Optional.empty();
        }
    }

    private static String reflectedDataType(String typeName) {
        String t = typeName == null ? "" : typeName.toLowerCase(Locale.ROOT);
        if (t.contains("json")) {
            return "json";
        }
        if (t.contains("bool") || "bit".equals(t) || "tinyint(1)".equals(t)) {
            return "boolean";
        }
        if (t.contains("bigint") || "int8".equals(t) || "bigserial".equals(t)) {
            return "bigint";
        }
        if (t.contains("int") || t.contains("serial")) {
            return "integer";
        }
        if (t.contains("timestamp") || t.contains("datetime") || "date".equals(t)) {
            return "datetime";
        }
        if (t.contains("double") || t.contains("float") || t.contains("real") || t.contains("numeric")
                || t.contains("decimal")) {
            return "double";
        }
        if (t.contains("text") || t.contains("clob")) {
            return "text";
        }
        return "string";
    }

    /**
     * Single model lookup for read paths: when the registry misses, try reflection self-healing.
     *
     * <p>Read paths only. Write paths (create/update/delete) keep the strict registry: a reflected model carries no
     * TableDefinition defaults, and a write to an unregistered table is a storage-stack version mismatch that must
     * fail explicitly.
     */
    private Optional<TableDefinition> resolveModel(String tableName) {
        TableDefinition model = tableModels.get(tableName);
        if (model == null) {
            model = reflectedModels.get(tableName);
        }
        if (model == null) {
            return reflectUnregisteredModel(tableName);
        }
        return Optional.of(model);
    }

    private TableDefinition requireRegistered(String tableName) {
        TableDefinition model = tableModels.get(tableName);
        if (model == null) {
            LOG.error("Table not initialized: table={}", tableName);
            throw new IllegalArgumentException("Table " + tableName + " not initialized");
        }
        return model;
    }

    private TableDefinition requireReadable(String tableName) {
        Optional<TableDefinition> model = resolveModel(tableName);
        if (model.isEmpty()) {
            LOG.error("Table not initialized: table={}", tableName);
            throw new IllegalArgumentException("Table " + tableName + " not initialized");
        }
        return model.get();
    }

    // ------------------------------------------------------------------ values

    private static String kind(ColumnDefinition col) {
        return col.getDataType().toLowerCase(Locale.ROOT);
    }

    private static boolean isJson(ColumnDefinition col) {
        return "json".equals(kind(col));
    }

    private static boolean isDateTime(ColumnDefinition col) {
        String k = kind(col);
        return "datetime".equals(k) || "datetime3".equals(k);
    }

    private boolean isTimestampTz(ColumnDefinition col) {
        return DIALECT_POSTGRESQL.equals(getDialectName()) && isDateTime(col)
                && getCreateColumnType(col).contains("WITH TIME ZONE");
    }

    private String placeholder(ColumnDefinition col) {
        if (isJson(col) && DIALECT_POSTGRESQL.equals(getDialectName())) {
            return "CAST(? AS JSON)";
        }
        return "?";
    }

    /**
     * Converts a Java value to the JDBC bind value for a column of a registered (or reflected) table, using the
     * same conventions as the CRUD methods (JSON text, UTC datetimes, SQLite 0/1 booleans).
     *
     * @param tableName table name
     * @param column column name
     * @param value Java value
     * @return bind value
     */
    public Object toDbValue(String tableName, String column, Object value) {
        TableDefinition model = requireReadable(tableName);
        ColumnDefinition col = model.getColumn(column).orElseThrow(() -> unknownColumn(tableName, column));
        return bindValue(col, value);
    }

    private Object bindValue(ColumnDefinition col, Object value) {
        if (value == null) {
            return value;
        }
        String k = kind(col);
        if ("json".equals(k)) {
            return JsonColumnCodec.dumps(value);
        }
        if (isDateTime(col)) {
            if (value instanceof CharSequence && !DIALECT_SQLITE.equals(getDialectName())) {
                // Strings are passed to the driver unchanged (as the Python drivers do for MySQL/PostgreSQL).
                return value.toString();
            }
            LocalDateTime utc = DbValues.toUtcLocalDateTime(value);
            if (DIALECT_SQLITE.equals(getDialectName())) {
                return DbValues.formatSqlite(utc);
            }
            if (isTimestampTz(col)) {
                return utc.atOffset(ZoneOffset.UTC);
            }
            return utc;
        }
        if (("boolean".equals(k) || "bool".equals(k)) && value instanceof Boolean
                && DIALECT_SQLITE.equals(getDialectName())) {
            return (Boolean) value ? 1 : 0;
        }
        if (value instanceof Enum) {
            return value.toString();
        }
        return value;
    }

    /**
     * Row mapper converting result columns of the table to Java values (JSON parsed, datetimes as UTC
     * {@link LocalDateTime}, booleans, Integer/Long/Double numbers).
     *
     * @param tableName registered or reflectable table
     * @return row mapper
     */
    public RowMapper<Map<String, Object>> getRowMapper(String tableName) {
        return rowMapper(requireReadable(tableName));
    }

    private RowMapper<Map<String, Object>> rowMapper(TableDefinition model) {
        return (rs, rowNum) -> {
            ResultSetMetaData md = rs.getMetaData();
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String label = md.getColumnLabel(i);
                Optional<ColumnDefinition> col = model.getColumn(label);
                if (col.isEmpty()) {
                    for (ColumnDefinition candidate : model.columns()) {
                        if (candidate.getName().equalsIgnoreCase(label)) {
                            col = Optional.of(candidate);
                            break;
                        }
                    }
                }
                if (col.isPresent()) {
                    row.put(col.get().getName(), readValue(rs, i, md, col.get()));
                } else {
                    row.put(label, DbValues.unwrapClob(rs.getObject(i)));
                }
            }
            return row;
        };
    }

    private Object readValue(ResultSet rs, int i, ResultSetMetaData md, ColumnDefinition col) throws SQLException {
        String k = kind(col);
        if (isDateTime(col)) {
            return readDateTime(rs, i, md);
        }
        switch (k) {
            case "json": {
                Object raw = DbValues.unwrapClob(rs.getObject(i));
                if (raw == null) {
                    return raw;
                }
                String text = raw instanceof byte[] ? new String((byte[]) raw, java.nio.charset.StandardCharsets.UTF_8)
                        : raw.toString();
                return JsonColumnCodec.loads(text);
            }
            case "boolean":
            case "bool":
                return DbValues.toBoolean(rs.getObject(i));
            case "integer":
            case "int":
                return DbValues.toInteger(rs.getObject(i));
            case "bigint":
                return DbValues.toLong(rs.getObject(i));
            case "float":
            case "double":
            case "decimal":
            case "number":
            case "real":
                return DbValues.toDouble(rs.getObject(i));
            default:
                return rs.getString(i);
        }
    }

    private Object readDateTime(ResultSet rs, int i, ResultSetMetaData md) throws SQLException {
        String dialect = getDialectName();
        if (DIALECT_SQLITE.equals(dialect)) {
            Object raw = rs.getObject(i);
            return raw == null ? raw : DbValues.toUtcLocalDateTime(raw);
        }
        if (DIALECT_POSTGRESQL.equals(dialect) && "timestamptz".equalsIgnoreCase(md.getColumnTypeName(i))) {
            OffsetDateTime odt = rs.getObject(i, OffsetDateTime.class);
            return odt == null ? odt : DbValues.toUtcLocalDateTime(odt);
        }
        try {
            return rs.getObject(i, LocalDateTime.class);
        } catch (SQLException unsupported) {
            LOG.trace("Driver cannot read LocalDateTime directly, converting raw value", unsupported);
            Object raw = rs.getObject(i);
            return raw == null ? raw : DbValues.toUtcLocalDateTime(raw);
        }
    }

    private static IllegalArgumentException unknownColumn(String tableName, String column) {
        return new IllegalArgumentException("Table " + tableName + " has no column '" + column + "'");
    }

    // ------------------------------------------------------------------ filters

    private static boolean isMultiValue(Object value) {
        return value instanceof Collection || (value != null && value.getClass().isArray());
    }

    private static List<Object> multiValues(Object value) {
        List<Object> out = new ArrayList<>();
        if (value instanceof Collection) {
            out.addAll((Collection<?>) value);
        } else {
            int n = Array.getLength(value);
            for (int i = 0; i < n; i++) {
                out.add(Array.get(value, i));
            }
        }
        return out;
    }

    /**
     * Builds the WHERE clause: scalars use equality ({@code null} = {@code IS NULL}); list/tuple/set values use SQL
     * {@code IN (...)} (an empty collection matches nothing).
     */
    private String whereClause(TableDefinition model, Map<String, ?> filters, List<Object> args) {
        if (filters == null || filters.isEmpty()) {
            return "";
        }
        List<String> conditions = new ArrayList<>();
        for (Map.Entry<String, ?> entry : filters.entrySet()) {
            ColumnDefinition col = model.getColumn(entry.getKey())
                    .orElseThrow(() -> unknownColumn(model.tableName(), entry.getKey()));
            String quoted = quoteIdentifier(col.getName());
            Object value = entry.getValue();
            if (isMultiValue(value)) {
                List<Object> values = multiValues(value);
                if (values.isEmpty()) {
                    conditions.add("1 != 1");
                    continue;
                }
                List<String> phs = new ArrayList<>();
                for (Object v : values) {
                    phs.add(placeholder(col));
                    args.add(bindValue(col, v));
                }
                conditions.add(quoted + " IN (" + String.join(", ", phs) + ")");
            } else if (value == null) {
                conditions.add(quoted + " IS NULL");
            } else {
                conditions.add(quoted + " = " + placeholder(col));
                args.add(bindValue(col, value));
            }
        }
        return " WHERE " + String.join(" AND ", conditions);
    }

    private String selectColumns(TableDefinition model) {
        List<String> cols = new ArrayList<>();
        for (ColumnDefinition col : model.columns()) {
            cols.add(quoteIdentifier(col.getName()));
        }
        return String.join(", ", cols);
    }

    // ------------------------------------------------------------------ CRUD

    private static String recordClassName(String tableName) {
        if (tableName.isEmpty()) {
            return "Record";
        }
        return tableName.substring(0, 1).toUpperCase(Locale.ROOT) + tableName.substring(1).toLowerCase(Locale.ROOT)
                + "Record";
    }

    @Override
    public Map<String, Object> create(String tableName, Map<String, ?> data) {
        LOG.debug("Creating record: table={}", tableName);
        TableDefinition model = requireRegistered(tableName);
        for (String key : data.keySet()) {
            if (model.getColumn(key).isEmpty()) {
                throw new IllegalArgumentException(
                        "'" + key + "' is an invalid keyword argument for " + recordClassName(tableName));
            }
        }
        List<String> columns = new ArrayList<>();
        List<String> placeholders = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        Map<String, Object> bound = new LinkedHashMap<>();
        for (ColumnDefinition col : model.columns()) {
            Object value = data.get(col.getName());
            boolean given = data.containsKey(col.getName()) && (value != null || isJson(col));
            if (!given) {
                // The ORM omits a None value of a non-JSON column, so the column default applies.
                Optional<Object> fallback = col.resolveDefault();
                if (fallback.isEmpty()) {
                    continue;
                }
                value = fallback.get();
            }
            columns.add(quoteIdentifier(col.getName()));
            placeholders.add(placeholder(col));
            // A JSON column given as None stores JSON null (SQLAlchemy JSON evaluates None).
            args.add(value == null ? "null" : bindValue(col, value));
            bound.put(col.getName(), value);
        }
        String sql;
        if (columns.isEmpty()) {
            sql = DIALECT_MYSQL.equals(getDialectName()) ? "INSERT INTO " + quoteIdentifier(tableName) + " () VALUES ()"
                    : "INSERT INTO " + quoteIdentifier(tableName) + " DEFAULT VALUES";
        } else {
            sql = "INSERT INTO " + quoteIdentifier(tableName) + " (" + String.join(", ", columns) + ") VALUES ("
                    + String.join(", ", placeholders) + ")";
        }
        List<String> pkNames = model.getPrimaryKeyColumns();
        Optional<String> generatedPk = pkNames.size() == 1 && !bound.containsKey(pkNames.get(0))
                && INTEGER_TYPES.contains(kind(model.getColumn(pkNames.get(0)).orElseThrow()))
                ? Optional.of(pkNames.get(0)) : Optional.empty();
        Optional<Object> generated = insert(sql, args, generatedPk);
        if (generatedPk.isPresent() && generated.isPresent()) {
            bound.put(generatedPk.get(), generated.get());
        }
        Map<String, Object> pkFilter = new LinkedHashMap<>();
        for (String pk : pkNames) {
            pkFilter.put(pk, bound.get(pk));
        }
        Map<String, Object> record;
        if (!pkNames.isEmpty() && !pkFilter.containsValue(null)) {
            record = selectOne(model, pkFilter).orElseGet(() -> projectRow(model, bound));
        } else {
            record = projectRow(model, bound);
        }
        LOG.debug("Record created: table={}", tableName);
        return record;
    }

    private Map<String, Object> projectRow(TableDefinition model, Map<String, Object> bound) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (ColumnDefinition col : model.columns()) {
            row.put(col.getName(), bound.get(col.getName()));
        }
        return row;
    }

    private Optional<Object> insert(String sql, List<Object> args, Optional<String> generatedPk) {
        String dialect = getDialectName();
        Optional<Object> key = getJdbcTemplate().execute((ConnectionCallback<Optional<Object>>) con -> {
            PreparedStatement ps;
            if (generatedPk.isEmpty() || DIALECT_SQLITE.equals(dialect)) {
                ps = con.prepareStatement(sql);
            } else if (DIALECT_POSTGRESQL.equals(dialect)) {
                ps = con.prepareStatement(sql, new String[] {generatedPk.get()});
            } else {
                ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            }
            try (PreparedStatement stmt = ps) {
                new ArgumentPreparedStatementSetter(args.toArray()).setValues(stmt);
                stmt.executeUpdate();
                if (generatedPk.isEmpty()) {
                    return Optional.empty();
                }
                if (DIALECT_SQLITE.equals(dialect)) {
                    try (Statement s = con.createStatement();
                            ResultSet rs = s.executeQuery("SELECT last_insert_rowid()")) {
                        return rs.next() ? Optional.ofNullable(DbValues.toInteger(rs.getObject(1))) : Optional.empty();
                    }
                }
                try (ResultSet keys = stmt.getGeneratedKeys()) {
                    return keys.next() ? Optional.ofNullable(DbValues.toInteger(keys.getObject(1)))
                            : Optional.empty();
                }
            }
        });
        return key == null ? Optional.empty() : key;
    }

    private Optional<Map<String, Object>> selectOne(TableDefinition model, Map<String, ?> filters) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT " + selectColumns(model) + " FROM " + quoteIdentifier(model.tableName())
                + whereClause(model, filters, args) + " LIMIT 2";
        List<Map<String, Object>> rows = getJdbcTemplate().query(sql, rowMapper(model), args.toArray());
        if (rows.size() > 1) {
            throw new IncorrectResultSizeDataAccessException(
                    "Multiple rows were found when one or none was required", 1);
        }
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<Map<String, Object>> get(String tableName, Map<String, ?> filters) {
        LOG.debug("Getting record: table={}, filters={}", tableName, filters);
        TableDefinition model = requireReadable(tableName);
        Optional<Map<String, Object>> record = selectOne(model, filters);
        LOG.debug("Record found: table={}, found={}", tableName, record.isPresent());
        return record;
    }

    /**
     * Builds the re-read filters after an update commit.
     *
     * <p>The new value of an incremented column lives in the database, so the original filter value no longer
     * matches. When the filters contain the full primary key, re-read by primary key only. Without increment
     * columns the remaining filters are used; when nothing remains an empty map is returned and a singleton table
     * reads its single row.
     */
    private static Map<String, Object> filtersForReread(TableDefinition model, Map<String, ?> filters,
            Map<String, ?> data) {
        Set<String> incrementKeys = new LinkedHashSet<>();
        for (Map.Entry<String, ?> entry : data.entrySet()) {
            if (ColumnIncrement.isIncrement(entry.getValue())) {
                incrementKeys.add(entry.getKey());
            }
        }
        List<String> pkNames = model.getPrimaryKeyColumns();
        boolean fullPk = !pkNames.isEmpty();
        for (String name : pkNames) {
            if (!filters.containsKey(name) || incrementKeys.contains(name) || isMultiValue(filters.get(name))) {
                fullPk = false;
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (fullPk) {
            for (String name : pkNames) {
                out.put(name, filters.get(name));
            }
            return out;
        }
        for (Map.Entry<String, ?> entry : filters.entrySet()) {
            if (!incrementKeys.contains(entry.getKey())) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    @Override
    public Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters, Map<String, ?> data) {
        LOG.debug("Updating record: table={}, filters={}", tableName, filters);
        TableDefinition model = requireRegistered(tableName);
        Map<String, ?> safeFilters = filters == null ? Map.of() : filters;
        List<String> assignments = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (Map.Entry<String, ?> entry : data.entrySet()) {
            ColumnDefinition col = model.getColumn(entry.getKey())
                    .orElseThrow(() -> new IllegalArgumentException("Unconsumed column names: " + entry.getKey()));
            String quoted = quoteIdentifier(col.getName());
            Object value = entry.getValue();
            if (ColumnIncrement.isIncrement(value)) {
                // Compiled to "SET col = col + 1": the value is taken from the row when the statement runs.
                assignments.add(quoted + " = " + quoted + " + 1");
            } else {
                assignments.add(quoted + " = " + placeholder(col));
                args.add(value == null && isJson(col) ? "null" : bindValue(col, value));
            }
        }
        if (assignments.isEmpty()) {
            throw new IllegalArgumentException("No values to update for table " + tableName);
        }
        String sql = "UPDATE " + quoteIdentifier(tableName) + " SET " + String.join(", ", assignments)
                + whereClause(model, safeFilters, args);
        int rowcount = getJdbcTemplate().update(sql, args.toArray());
        LOG.debug("Record updated: table={}", tableName);
        if (rowcount == 0) {
            // SQLite also reports 0 for "WHERE matched but values unchanged" on some drivers. Re-read with the
            // original filters: found means the row is still there, not found means nothing was updated.
            return get(tableName, safeFilters);
        }
        // The old value of an incremented column no longer matches. Re-read by primary key when present,
        // otherwise drop the incremented columns.
        return get(tableName, filtersForReread(model, safeFilters, data));
    }

    @Override
    public boolean delete(String tableName, Map<String, ?> filters) {
        LOG.debug("Deleting record: table={}, filters={}", tableName, filters);
        TableDefinition model = requireRegistered(tableName);
        List<Object> args = new ArrayList<>();
        String sql = "DELETE FROM " + quoteIdentifier(tableName) + whereClause(model, filters, args);
        boolean deleted = getJdbcTemplate().update(sql, args.toArray()) > 0;
        LOG.debug("Record deleted: table={}, deleted={}", tableName, deleted);
        return deleted;
    }

    @Override
    public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset) {
        return listRecords(tableName, filters, limit, offset, (List<Map.Entry<String, Boolean>>) null);
    }

    /**
     * Lists records ordered by a string spec: {@code "field"} ascending, {@code "field DESC"} or {@code "-field"}
     * descending.
     *
     * @param tableName table name
     * @param filters filter conditions or null
     * @param limit maximum number of records
     * @param offset offset
     * @param orderBy order spec, null/empty for none
     * @return records
     */
    @Override
    public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset,
            String orderBy) {
        List<Map.Entry<String, Boolean>> order = new ArrayList<>();
        if (orderBy != null && !orderBy.isEmpty()) {
            String[] orderParts = orderBy.strip().split("\\s+");
            String field = orderParts[0].replaceFirst("^-+", "");
            boolean isDesc = orderParts.length > 1 && "DESC".equals(orderParts[1].toUpperCase(Locale.ROOT));
            isDesc = isDesc || orderBy.startsWith("-");
            order.add(new AbstractMap.SimpleEntry<>(field, isDesc));
        }
        return listRecords(tableName, filters, limit, offset, order);
    }

    /**
     * Lists records ordered by (field, descending) pairs.
     *
     * @param tableName table name
     * @param filters filter conditions or null
     * @param limit maximum number of records
     * @param offset offset
     * @param orderBy (field, isDesc) pairs, null/empty for none
     * @return records
     */
    @Override
    public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit, int offset,
            List<Map.Entry<String, Boolean>> orderBy) {
        LOG.debug("Listing records: table={}, filters={}, limit={}, offset={}", tableName, filters, limit, offset);
        TableDefinition model = requireReadable(tableName);
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT ").append(selectColumns(model)).append(" FROM ")
                .append(quoteIdentifier(tableName)).append(whereClause(model, filters, args));
        if (orderBy != null && !orderBy.isEmpty()) {
            List<String> terms = new ArrayList<>();
            for (Map.Entry<String, Boolean> term : orderBy) {
                ColumnDefinition col = model.getColumn(term.getKey())
                        .orElseThrow(() -> unknownColumn(tableName, term.getKey()));
                terms.add(quoteIdentifier(col.getName()) + (Boolean.TRUE.equals(term.getValue()) ? " DESC" : ""));
            }
            sql.append(" ORDER BY ").append(String.join(", ", terms));
        }
        sql.append(" LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        List<Map<String, Object>> records = getJdbcTemplate().query(sql.toString(), rowMapper(model), args.toArray());
        LOG.debug("Records listed: table={}, count={}", tableName, records.size());
        return records;
    }

    @Override
    public long countRecords(String tableName, Map<String, ?> filters) {
        LOG.debug("Counting records: table={}, filters={}", tableName, filters);
        TableDefinition model = requireReadable(tableName);
        List<Object> args = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM " + quoteIdentifier(tableName) + whereClause(model, filters, args);
        Long n = getJdbcTemplate().queryForObject(sql, Long.class, args.toArray());
        long count = n == null ? 0L : n;
        LOG.debug("Records counted: table={}, count={}", tableName, count);
        return count;
    }
}
