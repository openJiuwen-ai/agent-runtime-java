/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;

/**
 * Execution-usage storage for A4P intent tokens with an {@code executionPolicy}, matching Python
 * {@code SQLiteIntentTokenUsageStore}.
 *
 * @since 2026-12-30
 */
public interface A4PIntentTokenUsageStore {
    /**
     * No-op store used when no database path is configured; tokens without executionPolicy never call it.
     */
    A4PIntentTokenUsageStore IN_MEMORY = new A4PIntentTokenUsageStore() {
        private final java.util.Map<String, Integer> usage = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.Map<String, String> policy = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public synchronized ConsumeResult consume(String tokenId, int maxExecutions, long expireAtEpoch) {
            String expected = maxExecutions + ":" + expireAtEpoch;
            String stored = policy.putIfAbsent(tokenId, expected);
            if (stored != null && !stored.equals(expected)) {
                throw new A4PException("TOKEN_USAGE_STORE_ERROR",
                        "Stored intent token usage policy does not match the signed token");
            }
            int used = usage.getOrDefault(tokenId, 0);
            if (used >= maxExecutions) {
                return new ConsumeResult(false, used, "Token execution usage exceeded");
            }
            usage.put(tokenId, used + 1);
            return new ConsumeResult(true, used + 1, "");
        }
    };

    /**
     * Consumes one execution from a token.
     *
     * @param tokenId token id
     * @param maxExecutions signed execution limit
     * @param expireAtEpoch token expiry in epoch seconds
     * @return consumption result
     */
    ConsumeResult consume(String tokenId, int maxExecutions, long expireAtEpoch);

    /**
     * Result of consuming one execution.
     *
     * @param isConsumed whether consumed
     * @param executionsUsed executions used after this call
     * @param reason failure reason when not consumed
     */
    record ConsumeResult(boolean isConsumed, int executionsUsed, String reason) {
    }

    /**
     * SQLite-backed token usage store.
     *
     * @since 2026-12-30
     */
    final class SqliteStore implements A4PIntentTokenUsageStore {
        private static final Logger LOG = LoggerFactory.getLogger(SqliteStore.class);
        private static final int TIMEOUT_SECONDS = 5;

        private final Path path;
        private final Clock clock;

        /**
         * Creates the store.
         *
         * @param path SQLite file
         * @param clock clock
         */
        public SqliteStore(Path path, Clock clock) {
            this.path = path.toAbsolutePath().normalize();
            this.clock = clock;
        }

        @Override
        public ConsumeResult consume(String tokenId, int maxExecutions, long expireAtEpoch) {
            String normalized = normalizedTokenId(tokenId);
            ensureDirectory();
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path)) {
                connection.setAutoCommit(false);
                prepareSchema(connection);
                return consumeExecution(connection, normalized, maxExecutions, expireAtEpoch);
            } catch (SQLException error) {
                LOG.warn("intent token usage store failed path={}", path, error);
                throw new A4PException("TOKEN_USAGE_STORE_ERROR", "Intent token usage store unavailable", error);
            }
        }

        private static String normalizedTokenId(String tokenId) {
            String normalized = tokenId == null ? "" : tokenId.strip();
            if (normalized.isEmpty()) {
                throw new A4PException("TOKEN_USAGE_STORE_ERROR", "tokenId must not be empty");
            }
            return normalized;
        }

        private void ensureDirectory() {
            try {
                Path parent = path.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
            } catch (IOException error) {
                throw new A4PException("TOKEN_USAGE_STORE_ERROR", "Intent token usage store unavailable", error);
            }
        }

        private void prepareSchema(Connection connection) throws SQLException {
            try (Statement pragma = connection.createStatement()) {
                pragma.execute("PRAGMA busy_timeout = " + TIMEOUT_SECONDS * 1000);
                pragma.execute("CREATE TABLE IF NOT EXISTS intent_token_usage ("
                        + "token_id TEXT PRIMARY KEY, executions_used INTEGER NOT NULL, "
                        + "executions_limit INTEGER NOT NULL, expire_at_epoch INTEGER NOT NULL)");
                pragma.executeUpdate("DELETE FROM intent_token_usage WHERE expire_at_epoch <= "
                        + clock.instant().getEpochSecond());
            }
        }

        private ConsumeResult consumeExecution(Connection connection, String tokenId, int maxExecutions,
                long expireAtEpoch) throws SQLException {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT executions_used, executions_limit, expire_at_epoch FROM intent_token_usage "
                            + "WHERE token_id = ?")) {
                select.setString(1, tokenId);
                try (ResultSet row = select.executeQuery()) {
                    if (!row.next()) {
                        insertFirstExecution(connection, tokenId, maxExecutions, expireAtEpoch);
                        connection.commit();
                        return new ConsumeResult(true, 1, "");
                    }
                    return consumeExisting(connection, row, tokenId, maxExecutions, expireAtEpoch);
                }
            }
        }

        private static void insertFirstExecution(Connection connection, String tokenId, int maxExecutions,
                long expireAtEpoch) throws SQLException {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO intent_token_usage (token_id, executions_used, "
                            + "executions_limit, expire_at_epoch) VALUES (?, ?, ?, ?)")) {
                insert.setString(1, tokenId);
                insert.setInt(2, 1);
                insert.setInt(3, maxExecutions);
                insert.setLong(4, expireAtEpoch);
                insert.executeUpdate();
            }
        }

        private static ConsumeResult consumeExisting(Connection connection, ResultSet row, String tokenId,
                int maxExecutions, long expireAtEpoch) throws SQLException {
            int used = row.getInt(1);
            int storedLimit = row.getInt(2);
            long storedExpire = row.getLong(3);
            if (storedLimit != maxExecutions || storedExpire != expireAtEpoch) {
                throw new A4PException("TOKEN_USAGE_STORE_ERROR",
                        "Stored intent token usage policy does not match the signed token");
            }
            if (used >= maxExecutions) {
                connection.commit();
                return new ConsumeResult(false, used, "Token execution usage exceeded");
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE intent_token_usage SET executions_used = ? WHERE token_id = ?")) {
                update.setInt(1, used + 1);
                update.setString(2, tokenId);
                update.executeUpdate();
            }
            connection.commit();
            return new ConsumeResult(true, used + 1, "");
        }
    }
}
