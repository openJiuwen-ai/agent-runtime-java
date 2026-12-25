/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * JDBC repository over the existing Python {@code cron_policy} table.
 *
 * @since 0.1.5
 */
public class JdbcCronPolicyRepository implements CronPolicyRepository {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcCronPolicyRepository.class);

    private final DataSource dataSource;

    /**
     * Creates the repository.
     *
     * @param dataSource JDBC data source bound to the Gateway enterprise database
     */
    public JdbcCronPolicyRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Optional<CronPolicy> find() {
        String sql = "SELECT id, max_jobs_per_user, created_at, updated_at FROM cron_policy ORDER BY id ASC";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            if (!rs.next()) {
                return Optional.empty();
            }
            return Optional.of(new CronPolicy(
                    rs.getInt("id"),
                    coerce(rs.getObject("max_jobs_per_user")),
                    JdbcTemporalSupport.getInstant(rs, "created_at"),
                    JdbcTemporalSupport.getInstant(rs, "updated_at")));
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to read cron policy", exception);
        }
    }

    @Override
    public CronPolicy insert(int maxJobsPerUser) {
        Instant now = Instant.now();
        String sql = "INSERT INTO cron_policy (max_jobs_per_user, created_at, updated_at) VALUES (?, ?, ?)";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, maxJobsPerUser);
            JdbcTemporalSupport.setInstant(connection, statement, 2, now);
            JdbcTemporalSupport.setInstant(connection, statement, 3, now);
            statement.executeUpdate();
            return find().orElseThrow(() -> new CronPersistenceException("cron policy insert not readable", null));
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to insert cron policy", exception);
        }
    }

    @Override
    public CronPolicy update(int id, int maxJobsPerUser) {
        Instant now = Instant.now();
        String sql = "UPDATE cron_policy SET max_jobs_per_user = ?, updated_at = ? WHERE id = ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, maxJobsPerUser);
            JdbcTemporalSupport.setInstant(connection, statement, 2, now);
            statement.setInt(3, id);
            int rows = statement.executeUpdate();
            if (rows != 1) {
                throw new CronPersistenceException("failed to update cron policy", null);
            }
            return find().orElseThrow(() -> new CronPersistenceException("cron policy update not readable", null));
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to update cron policy", exception);
        }
    }

    @Override
    public void delete() {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM cron_policy")) {
            int rows = statement.executeUpdate();
            LOG.info("cron policy deleted rows={}", rows);
        } catch (SQLException exception) {
            throw new CronPersistenceException("failed to delete cron policy", exception);
        }
    }

    private static int coerce(Object raw) {
        if (raw instanceof Number number) {
            int value = number.intValue();
            return value < 0 ? CronPolicy.DEFAULT_MAX_JOBS_PER_USER : value;
        }
        return CronPolicy.DEFAULT_MAX_JOBS_PER_USER;
    }
}
