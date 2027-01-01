/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.TemplateSlot;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The JDBC implementation of the gateway store.
 *
 * <p>The SQL is deliberately portable: the tables the gateway creates use plain column types, so the same
 * statement runs on MySQL, PostgreSQL and the H2 engine the unit tests use. Column values of the JSON columns
 * are decoded with Jackson; a column that is not valid JSON stays a string, because the reserve columns of a
 * table may be activated before their content is written.
 *
 * <p>A failed query throws {@link IllegalStateException} instead of returning partial data: an enterprise
 * configuration that cannot be read must fail the request, not silently run on defaults.
 *
 * @since 2026-12-22
 */
public final class JdbcGatewayStore implements GatewayStore, GatewayAccess {
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * The columns the gateway declares with its {@code json} type, keyed by table name. The list mirrors the
     * gateway's table definitions under {@code agent_gateway/config/enterprise/tables}; a column missing
     * here would stay an opaque string and read as absent downstream.
     */
    private static final Map<String, Set<String>> JSON_COLUMNS = Map.ofEntries(
            Map.entry("instance_agent_resource", Set.of("match_expr", "data")),
            Map.entry("agent_template", Set.of("agent_tags", "template_ref", "data")),
            Map.entry("model_template", Set.of("model_type", "model_tags", "parameters", "data")),
            Map.entry("embedding_template", Set.of("embed_tags", "parameters", "client_config", "data")),
            Map.entry("skill_prebuilt_template", Set.of("data")),
            Map.entry("mcp_template", Set.of("mcp_entry", "data")),
            Map.entry("permissions_template", Set.of("body", "data")),
            Map.entry("workspace_quota_policy", Set.of("match_expr")),
            Map.entry("user_preference", Set.of("extras")),
            Map.entry("react_template", Set.of("data")),
            Map.entry("execution_guard_template", Set.of("body", "data")),
            Map.entry("advanced_config_template", Set.of("data")),
            Map.entry("source_config_template", Set.of("source_entry", "data")),
            Map.entry("extension_config_template", Set.of("hook_config", "custom_config", "data")),
            Map.entry("a2a_access_policy_template", Set.of("member_template_ids", "data")));

    private final GatewayConnectionPool pool;
    private final boolean isSqlite;

    /**
     * Wraps a pool; closing the store closes the pool, so the two share one lifecycle.
     *
     * @param pool the connection pool the store reads and writes through
     */
    public JdbcGatewayStore(GatewayConnectionPool pool) {
        this(pool, false);
    }

    /**
     * SQLite writes ISO timestamps just as the Python/SQLAlchemy gateway does.
     *
     * @param pool the connection pool the store reads and writes through
     * @param isSqlite whether the database is SQLite
     */
    private JdbcGatewayStore(GatewayConnectionPool pool, boolean isSqlite) {
        this.pool = java.util.Objects.requireNonNull(pool, "pool is required");
        this.isSqlite = isSqlite;
    }

    /**
     * Creates a store for a SQLite database, which stores timestamps the way the Python gateway does.
     *
     * @param pool the connection pool the store reads and writes through
     * @return the store
     */
    public static JdbcGatewayStore sqlite(GatewayConnectionPool pool) {
        return new JdbcGatewayStore(pool, true);
    }

    @Override
    public Optional<Map<String, Object>> findInstanceAgentResource(String resourceId) {
        return single("instance_agent_resource", "resource_id", resourceId);
    }

    @Override
    public Optional<Map<String, Object>> findAgentTemplate(String templateId) {
        return single("agent_template", "template_id", templateId);
    }

    @Override
    public List<Map<String, Object>> findEnabledTemplates(TemplateSlot slot, Collection<String> templateIds) {
        return list(slot.table(), slot.idColumn(), templateIds);
    }

    private Optional<Map<String, Object>> single(String table, String idColumn, String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT * FROM " + table + " WHERE enabled = ? AND " + idColumn + " = ?";
        Set<String> jsonColumns = JSON_COLUMNS.get(table);
        try {
            return withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setBoolean(1, true);
                    statement.setString(2, id.strip());
                    try (ResultSet resultSet = statement.executeQuery()) {
                        return resultSet.next() ? Optional.of(row(resultSet, jsonColumns))
                                : Optional.<Map<String, Object>>empty();
                    }
                }
            });
        } catch (SQLException error) {
            throw new IllegalStateException("gateway store query failed: " + table + " " + idColumn + "=" + id,
                    error);
        }
    }

    private List<Map<String, Object>> list(String table, String idColumn, Collection<String> ids) {
        List<String> refs = distinct(ids);
        if (refs.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(table)
                .append(" WHERE enabled = ? AND ").append(idColumn).append(" IN (");
        for (int index = 0; index < refs.size(); index++) {
            sql.append(index == 0 ? "?" : ", ?");
        }
        sql.append(")");
        String query = sql.toString();
        Set<String> jsonColumns = JSON_COLUMNS.get(table);
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        try {
            withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(query)) {
                    statement.setBoolean(1, true);
                    for (int index = 0; index < refs.size(); index++) {
                        statement.setString(index + 2, refs.get(index));
                    }
                    try (ResultSet resultSet = statement.executeQuery()) {
                        while (resultSet.next()) {
                            Map<String, Object> row = row(resultSet, jsonColumns);
                            String id = String.valueOf(row.getOrDefault(idColumn, "")).strip();
                            if (!id.isEmpty()) {
                                byId.put(id, row);
                            }
                        }
                    }
                }
                return null;
            });
        } catch (SQLException error) {
            throw new IllegalStateException("gateway store query failed: " + table + " " + refs, error);
        }
        List<Map<String, Object>> ordered = new ArrayList<>();
        for (String ref : refs) {
            Map<String, Object> row = byId.get(ref);
            if (row != null) {
                ordered.add(row);
            }
        }
        return List.copyOf(ordered);
    }

    @Override
    public List<Map<String, Object>> findWorkspaceQuotaPolicies() {
        return query("workspace_quota_policy",
                "SELECT * FROM workspace_quota_policy WHERE enabled = ? ORDER BY priority",
                statement -> statement.setBoolean(1, true));
    }

    @Override
    public List<Map<String, Object>> findLoggingConfigs() {
        return query("logging_config", "SELECT * FROM logging_config ORDER BY revision", statement -> {
        });
    }

    @Override
    public Optional<Map<String, Object>> findTaskMemoryConfig() {
        List<Map<String, Object>> rows = query("task_memory_config",
                "SELECT * FROM task_memory_config", statement -> {
                });
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<Map<String, Object>> findUserPreference(String userId) {
        List<Map<String, Object>> rows = query("user_preference",
                "SELECT * FROM user_preference WHERE user_id = ?", statement -> statement.setString(1, userId));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId, String botId) {
        List<Map<String, Object>> rows = query("workspace_quota_usage", "SELECT * FROM workspace_quota_usage "
                + "WHERE user_id = ? AND group_id = ? AND bot_id = ?", statement -> {
            statement.setString(1, userId);
            statement.setString(2, groupId);
            statement.setString(3, botId);
        });
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public void insertWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                                          LocalDateTime reportedAt) {
        update("INSERT INTO workspace_quota_usage (user_id, group_id, bot_id, agent_id, used_bytes, reported_at, "
                + "created_at, updated_at) VALUES (?, ?, ?, '', ?, ?, ?, ?)", statement -> {
            statement.setString(1, userId);
            statement.setString(2, groupId);
            statement.setString(3, botId);
            statement.setLong(4, Math.max(0, usedBytes));
            statement.setString(5, timestamp(reportedAt));
            statement.setString(6, timestamp(reportedAt));
            statement.setString(7, timestamp(reportedAt));
        });
    }

    @Override
    public void updateWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                                          LocalDateTime reportedAt) {
        update("UPDATE workspace_quota_usage SET used_bytes = ?, reported_at = ?, updated_at = ? "
                + "WHERE user_id = ? AND group_id = ? AND bot_id = ?", statement -> {
            statement.setLong(1, Math.max(0, usedBytes));
            statement.setString(2, timestamp(reportedAt));
            statement.setString(3, timestamp(reportedAt));
            statement.setString(4, userId);
            statement.setString(5, groupId);
            statement.setString(6, botId);
        });
    }

    /**
     * Reads every row a statement selects.
     *
     * @param table the table the statement reads from
     * @param sql the SQL statement to run
     * @param setting the statement setting applied before the statement runs
     * @return every row the statement selects
     * @throws IllegalStateException when the statement fails
     */
    private List<Map<String, Object>> query(String table, String sql, SqlSetting setting) {
        Set<String> jsonColumns = JSON_COLUMNS.getOrDefault(table, Set.of());
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    setting.apply(statement);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        while (resultSet.next()) {
                            rows.add(row(resultSet, jsonColumns));
                        }
                    }
                }
                return null;
            });
        } catch (SQLException error) {
            throw new IllegalStateException("gateway store query failed: " + table, error);
        }
        return List.copyOf(rows);
    }

    /**
     * Runs one write.
     *
     * @param sql the SQL statement to run
     * @param setting the statement setting applied before the statement runs
     * @throws IllegalStateException when the statement fails
     */
    private void update(String sql, SqlSetting setting) {
        try {
            withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    setting.apply(statement);
                    statement.executeUpdate();
                }
                return null;
            });
        } catch (SQLException error) {
            throw new IllegalStateException("gateway store write failed", error);
        }
    }

    /**
     * Binds the parameters of a statement.
     */
    @FunctionalInterface
    private interface SqlSetting {
        /**
         * Binds the parameters of the statement before the statement runs.
         *
         * @param statement the statement whose parameters are bound
         * @throws SQLException when a parameter cannot be bound
         */
        void apply(PreparedStatement statement) throws SQLException;
    }

    /**
     * Runs one unit of work on a borrowed connection and hands the connection back afterwards, whether the
     * work succeeded or failed: the pool is small, and a connection that is not returned is lost to every
     * later query.
     *
     * @param work the unit of work to run
     * @return the result of the work
     * @throws SQLException when borrowing a connection or running the work fails
     */
    private <T> T withConnection(SqlWork<T> work) throws SQLException {
        Connection connection = pool.borrow();
        try {
            return work.run(connection);
        } finally {
            pool.release(connection);
        }
    }

    /**
     * One unit of work on a pooled connection.
     */
    @FunctionalInterface
    private interface SqlWork<T extends Object> {
        /**
         * Runs the unit of work on the connection it is given.
         *
         * @param connection the pooled connection the work runs on
         * @return the result of the work
         * @throws SQLException when the work fails
         */
        T run(Connection connection) throws SQLException;
    }

    private String timestamp(LocalDateTime value) {
        return isSqlite ? value.toString().replace('T', ' ') + (value.getSecond() == 0 && value.getNano() == 0
                ? ":00" : "") : value.toString();
    }

    private Map<String, Object> row(ResultSet resultSet, Set<String> jsonColumns) throws SQLException {
        ResultSetMetaData meta = resultSet.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int column = 1; column <= meta.getColumnCount(); column++) {
            // The gateway names its columns in lower case; the label is folded so that the keys never
            // depend on how the engine folds unquoted identifiers.
            String name = meta.getColumnLabel(column).toLowerCase(Locale.ROOT);
            // A JSON column is read as text: the engines hand it back as different Java types (String on
            // MySQL, PGobject on PostgreSQL, byte[] on H2) while getString answers the document on all.
            Object value = jsonColumns.contains(name) ? decodeJson(resultSet.getString(column))
                    : columnValue(resultSet, column, meta.getColumnType(column));
            row.put(name, value);
        }
        return row;
    }

    private Object columnValue(ResultSet resultSet, int column, int sqlType) throws SQLException {
        if (isSqlite && (sqlType == Types.BOOLEAN || sqlType == Types.BIT)) {
            boolean isValue = resultSet.getBoolean(column);
            return resultSet.wasNull() ? null : isValue;
        }
        return resultSet.getObject(column);
    }

    private static Object decodeJson(String text) {
        if (text == null) {
            return null;
        }
        try {
            return JSON.readValue(text, Object.class);
        } catch (Exception error) {
            return text;
        }
    }

    private static List<String> distinct(Collection<String> ids) {
        Set<String> seen = new LinkedHashSet<>();
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                seen.add(id.strip());
            }
        }
        return new ArrayList<>(seen);
    }

    @Override
    public void close() {
        pool.close();
    }
}
