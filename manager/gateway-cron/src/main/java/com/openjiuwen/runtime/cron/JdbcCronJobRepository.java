/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * JDBC repository over the existing Python {@code cron_job} table.
 *
 * <p>The SQL keeps the exact table, column and index names of the Python
 * schema. No table, column or index is added. Every claim uses the same
 * conditional UPDATE shape as {@code agent_gateway/cron/db_schedule.py}.</p>
 *
 * @since 0.1.5
 */
public class JdbcCronJobRepository implements CronJobRepository {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcCronJobRepository.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String COLUMNS =
            "job_id, group_id, bot_id, user_id, name, description, cron_expr, timezone, "
                    + "wake_offset_seconds, enabled, expired, delete_after_run, mode, targets, "
                    + "session_id, chat_type, next_run_at, created_at, updated_at, data";
    private static final String SELECT_BASE = "SELECT " + COLUMNS + " FROM cron_job ";
    private static final String INSERT_SQL = "INSERT INTO cron_job (" + COLUMNS + ") "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String UPDATE_SQL = "UPDATE cron_job SET group_id = ?, bot_id = ?, user_id = ?, "
            + "name = ?, description = ?, cron_expr = ?, timezone = ?, wake_offset_seconds = ?, "
            + "enabled = ?, expired = ?, delete_after_run = ?, mode = ?, targets = ?, session_id = ?, "
            + "chat_type = ?, next_run_at = ?, updated_at = ?, data = ? WHERE job_id = ?";
    private static final String CLAIM_PERIODIC_SQL = "UPDATE cron_job SET next_run_at = ?, updated_at = ? "
            + "WHERE job_id = ? AND next_run_at = ? AND enabled = true AND expired = false";
    private static final String CLAIM_ONESHOT_SQL = "UPDATE cron_job SET expired = true, enabled = false, "
            + "updated_at = ? WHERE job_id = ? AND next_run_at = ? AND enabled = true AND expired = false";
    private static final String UPDATE_NEXT_RUN_SQL =
            "UPDATE cron_job SET next_run_at = ?, updated_at = ? WHERE job_id = ?";
    private static final String UPDATE_LAST_SESSION_SQL =
            "UPDATE cron_job SET data = ?, updated_at = ? WHERE job_id = ?";

    private final DataSource dataSource;

    /**
     * Creates the repository.
     *
     * @param dataSource JDBC data source bound to the Gateway enterprise database
     */
    public JdbcCronJobRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public List<CronJob> listByTenant(CronTenantIdentity tenant) {
        String sql = SELECT_BASE + "WHERE group_id = ? AND bot_id = ? AND user_id = ? "
                + "ORDER BY updated_at DESC";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenant.groupId());
            statement.setString(2, tenant.botId());
            statement.setString(3, tenant.userId());
            try (ResultSet rs = statement.executeQuery()) {
                List<CronJob> jobs = new ArrayList<>();
                while (rs.next()) {
                    CronJob job = mapRow(rs);
                    if (job != null) {
                        jobs.add(job);
                    }
                }
                return jobs;
            }
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to list cron jobs", exception);
        }
    }

    @Override
    public List<CronJob> listAll() {
        String sql = SELECT_BASE + "ORDER BY updated_at DESC";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            List<CronJob> jobs = new ArrayList<>();
            while (rs.next()) {
                CronJob job = mapRow(rs);
                if (job != null) {
                    jobs.add(job);
                }
            }
            return jobs;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to list cron jobs", exception);
        }
    }

    @Override
    public Optional<CronJob> findById(String jobId) {
        String sql = SELECT_BASE + "WHERE job_id = ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, jobId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(mapRow(rs));
            }
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to read cron job", exception);
        }
    }

    @Override
    public List<CronJob> listActive() {
        String sql = SELECT_BASE + "WHERE enabled = true AND expired = false ORDER BY next_run_at ASC";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            List<CronJob> jobs = new ArrayList<>();
            while (rs.next()) {
                CronJob job = mapRow(rs);
                if (job != null) {
                    jobs.add(job);
                }
            }
            return jobs;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to list active cron jobs", exception);
        }
    }

    @Override
    public boolean insert(CronJob job) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            bindInsert(connection, statement, job);
            statement.executeUpdate();
            return true;
        } catch (SQLException exception) {
            if (isDuplicateKey(exception)) {
                return false;
            }
            throw new CronPersistenceException("failed to insert cron job", exception);
        }
    }

    @Override
    public boolean update(CronJob job) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(UPDATE_SQL)) {
            statement.setString(1, job.getGroupId());
            statement.setString(2, job.getBotId());
            statement.setString(3, job.getUserId());
            statement.setString(4, job.getName());
            statement.setString(5, job.getDescription());
            statement.setString(6, job.getCronExpr());
            statement.setString(7, job.getTimezone());
            statement.setInt(8, job.getWakeOffsetSeconds());
            statement.setBoolean(9, job.isEnabled());
            statement.setBoolean(10, job.isExpired());
            statement.setBoolean(11, job.isDeleteAfterRun());
            statement.setString(12, job.getMode());
            statement.setString(13, job.getTargets());
            statement.setString(14, job.getSessionId());
            statement.setString(15, job.getChatType());
            JdbcTemporalSupport.setInstant(connection, statement, 16, job.getNextRunAt());
            JdbcTemporalSupport.setInstant(connection, statement, 17, job.getUpdatedAt());
            setData(connection, statement, 18, serializeData(job.getData()));
            statement.setString(19, job.getId());
            return statement.executeUpdate() == 1;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to update cron job", exception);
        }
    }

    @Override
    public boolean delete(String jobId) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM cron_job WHERE job_id = ?")) {
            statement.setString(1, jobId);
            return statement.executeUpdate() == 1;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to delete cron job", exception);
        }
    }

    @Override
    public boolean claimPeriodic(String jobId, Instant fireAtUtc, Instant nextRunAtUtc, Instant nowUtc) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(CLAIM_PERIODIC_SQL)) {
            JdbcTemporalSupport.setInstant(connection, statement, 1, nextRunAtUtc);
            JdbcTemporalSupport.setInstant(connection, statement, 2, nowUtc);
            statement.setString(3, jobId);
            JdbcTemporalSupport.setInstant(connection, statement, 4, fireAtUtc);
            boolean isClaimed = statement.executeUpdate() == 1;
            if (isClaimed) {
                LOG.info("cron periodic claim won jobId={} fireAt={} nextRunAt={}", jobId, fireAtUtc, nextRunAtUtc);
            }
            return isClaimed;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to claim periodic cron job", exception);
        }
    }

    @Override
    public boolean claimOneshot(String jobId, Instant fireAtUtc, Instant nowUtc) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(CLAIM_ONESHOT_SQL)) {
            JdbcTemporalSupport.setInstant(connection, statement, 1, nowUtc);
            statement.setString(2, jobId);
            JdbcTemporalSupport.setInstant(connection, statement, 3, fireAtUtc);
            boolean isClaimed = statement.executeUpdate() == 1;
            if (isClaimed) {
                LOG.info("cron one-shot claim won jobId={} fireAt={}", jobId, fireAtUtc);
            }
            return isClaimed;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to claim one-shot cron job", exception);
        }
    }

    @Override
    public boolean updateNextRunAt(String jobId, Instant nextRunAtUtc, Instant nowUtc) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(UPDATE_NEXT_RUN_SQL)) {
            JdbcTemporalSupport.setInstant(connection, statement, 1, nextRunAtUtc);
            JdbcTemporalSupport.setInstant(connection, statement, 2, nowUtc);
            statement.setString(3, jobId);
            return statement.executeUpdate() == 1;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to update next_run_at", exception);
        }
    }

    @Override
    public boolean updateLastSessionId(String jobId, String sessionId, Instant nowUtc) {
        CronJob existing = findById(jobId).orElse(null);
        if (existing == null) {
            return false;
        }
        Map<String, Object> data = new LinkedHashMap<>(existing.getData());
        if (sessionId == null || sessionId.isBlank()) {
            data.remove(CronJob.DATA_LAST_SESSION_ID);
        } else {
            data.put(CronJob.DATA_LAST_SESSION_ID, sessionId);
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(UPDATE_LAST_SESSION_SQL)) {
            setData(connection, statement, 1, serializeData(data));
            JdbcTemporalSupport.setInstant(connection, statement, 2, nowUtc);
            statement.setString(3, jobId);
            return statement.executeUpdate() == 1;
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to update last_session_id", exception);
        }
    }

    @Override
    public int countActiveByTenant(CronTenantIdentity tenant) {
        String sql = "SELECT COUNT(*) FROM cron_job WHERE group_id = ? AND bot_id = ? AND user_id = ? "
                + "AND enabled = true AND expired = false";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenant.groupId());
            statement.setString(2, tenant.botId());
            statement.setString(3, tenant.userId());
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to count active cron jobs", exception);
        }
    }

    private static void bindInsert(Connection connection, PreparedStatement statement, CronJob job)
            throws SQLException {
        statement.setString(1, job.getId());
        statement.setString(2, job.getGroupId());
        statement.setString(3, job.getBotId());
        statement.setString(4, job.getUserId());
        statement.setString(5, job.getName());
        statement.setString(6, job.getDescription());
        statement.setString(7, job.getCronExpr());
        statement.setString(8, job.getTimezone());
        statement.setInt(9, job.getWakeOffsetSeconds());
        statement.setBoolean(10, job.isEnabled());
        statement.setBoolean(11, job.isExpired());
        statement.setBoolean(12, job.isDeleteAfterRun());
        statement.setString(13, job.getMode());
        statement.setString(14, job.getTargets());
        statement.setString(15, job.getSessionId());
        statement.setString(16, job.getChatType());
        JdbcTemporalSupport.setInstant(connection, statement, 17, job.getNextRunAt());
        JdbcTemporalSupport.setInstant(connection, statement, 18, job.getCreatedAt());
        JdbcTemporalSupport.setInstant(connection, statement, 19, job.getUpdatedAt());
        setData(connection, statement, 20, serializeData(job.getData()));
    }

    private static void setData(Connection connection, PreparedStatement statement, int index, String json)
            throws SQLException {
        if (JdbcTemporalSupport.isPostgres(connection)) {
            if (json == null) {
                statement.setNull(index, Types.NULL);
            } else {
                // PostgreSQL json columns reject implicit varchar casts; Types.OTHER sends an untyped value.
                statement.setObject(index, json, Types.OTHER);
            }
            return;
        }
        if (json == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, json);
        }
    }

    private static String serializeData(Map<String, Object> data) {
        String result = null;
        if (data != null && !data.isEmpty()) {
            try {
                result = MAPPER.writeValueAsString(data);
            } catch (JsonProcessingException exception) {
                throw new CronPersistenceException("failed to serialize cron job data", exception);
            }
        }
        return result;
    }

    private static Map<String, Object> deserializeData(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            // Python SQLAlchemy JSON columns write ``cron_job.data`` as a JSON
            // string containing the object, so SQLite/PostgreSQL return a quoted
            // JSON document here. Accept both the quoted form and a plain object.
            if (node != null && node.isTextual()) {
                node = MAPPER.readTree(node.asText());
            }
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            Map<String, Object> parsed = MAPPER.convertValue(node, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            LOG.warn("ignore invalid cron_job.data JSON", exception);
            return Map.of();
        }
    }

    private static CronJob mapRow(ResultSet rs) throws SQLException {
        String jobId = rs.getString("job_id");
        CronJob result = null;
        if (jobId == null || jobId.isBlank()) {
            LOG.warn("skip cron_job row with empty job_id");
        } else {
            String description = rs.getString("description");
            result = CronJob.builder()
                    .id(jobId.trim())
                    .groupId(defaultString(rs.getString("group_id")))
                    .botId(defaultString(rs.getString("bot_id")))
                    .userId(defaultString(rs.getString("user_id")))
                    .name(defaultString(rs.getString("name")))
                    .description(description == null ? "" : description)
                    .cronExpr(defaultString(rs.getString("cron_expr")))
                    .timezone(defaultString(rs.getString("timezone"), "Asia/Shanghai"))
                    .wakeOffsetSeconds(rs.getInt("wake_offset_seconds"))
                    .enabled(rs.getBoolean("enabled"))
                    .expired(rs.getBoolean("expired"))
                    .deleteAfterRun(rs.getBoolean("delete_after_run"))
                    .mode(defaultString(rs.getString("mode"), "agent"))
                    .targets(defaultString(rs.getString("targets"), "web"))
                    .sessionId(rs.getString("session_id"))
                    .chatType(rs.getString("chat_type"))
                    .nextRunAt(JdbcTemporalSupport.getInstant(rs, "next_run_at"))
                    .createdAt(JdbcTemporalSupport.getInstant(rs, "created_at"))
                    .updatedAt(JdbcTemporalSupport.getInstant(rs, "updated_at"))
                    .data(deserializeData(rs.getString("data")))
                    .build();
        }
        return result;
    }

    private static String defaultString(String value) {
        return value == null ? "" : value.trim();
    }

    private static String defaultString(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static boolean isDuplicateKey(SQLException exception) {
        String state = exception.getSQLState();
        if (state != null && state.startsWith("23")) {
            return true;
        }
        String message = exception.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("duplicate") || lower.contains("unique") || lower.contains("constraint");
    }
}
