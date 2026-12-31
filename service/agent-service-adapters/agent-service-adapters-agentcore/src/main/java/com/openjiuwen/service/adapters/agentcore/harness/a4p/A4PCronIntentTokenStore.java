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
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent ownership store for A4P cron intent tokens, reading and writing the Python-compatible
 * {@code cron_intent_tokens.sqlite3} file.
 *
 * <p>Table: {@code cron_intent_tokens(cron_job_id TEXT PRIMARY KEY, token_json TEXT NOT NULL,
 * created_at_epoch INTEGER NOT NULL)}.</p>
 *
 * @since 2026-12-30
 */
public final class A4PCronIntentTokenStore {
    /** SQLite file name, matching Python {@code CRON_INTENT_TOKENS_DB_FILENAME}. */
    public static final String DB_FILENAME = "cron_intent_tokens.sqlite3";

    /** Schema version. */
    public static final int SCHEMA_VERSION = 1;
    private static final Logger LOG = LoggerFactory.getLogger(A4PCronIntentTokenStore.class);
    private static final int TIMEOUT_SECONDS = 5;

    private final Path path;
    private final Clock clock;

    /**
     * Creates the store.
     *
     * @param path SQLite database path
     * @param clock clock
     */
    public A4PCronIntentTokenStore(Path path, Clock clock) {
        this.path = path.toAbsolutePath().normalize();
        this.clock = clock;
    }

    /**
     * Returns the database path.
     *
     * @return database path
     */
    public Path path() {
        return path;
    }

    /**
     * Stores a token for a cron job; ignores blank ids, non-tokens and expired tokens.
     *
     * @param cronJobId cron job id
     * @param token intent token
     */
    public synchronized void put(String cronJobId, Map<String, Object> token) {
        String jobId = cronJobId == null ? "" : cronJobId.strip();
        if (jobId.isEmpty() || token == null || tokenExpired(token)) {
            return;
        }
        String encoded = json(token);
        try (Connection connection = connect()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO cron_intent_tokens (cron_job_id, token_json, created_at_epoch) "
                            + "VALUES (?, ?, ?) ON CONFLICT(cron_job_id) DO UPDATE SET "
                            + "token_json = excluded.token_json, created_at_epoch = excluded.created_at_epoch")) {
                statement.setString(1, jobId);
                statement.setString(2, encoded);
                statement.setLong(3, clock.instant().getEpochSecond());
                statement.executeUpdate();
            }
            connection.commit();
        } catch (SQLException error) {
            LOG.warn("cron intent token store put failed path={}", path, error);
            throw new A4PException("CRON_TOKEN_STORE_ERROR", "A4P cron intent token store unavailable", error);
        }
    }

    /**
     * Reads a valid token for a cron job, removing corrupted or expired entries.
     *
     * @param cronJobId cron job id
     * @return token, or an empty map when absent
     */
    public synchronized Map<String, Object> get(String cronJobId) {
        String jobId = cronJobId == null ? "" : cronJobId.strip();
        if (jobId.isEmpty() || !Files.exists(path)) {
            return Map.of();
        }
        String encoded;
        try (Connection connection = connect();
                PreparedStatement select = connection.prepareStatement(
                        "SELECT token_json FROM cron_intent_tokens WHERE cron_job_id = ?")) {
            select.setString(1, jobId);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) {
                    return Map.of();
                }
                encoded = row.getString(1);
            }
        } catch (SQLException error) {
            LOG.warn("cron intent token store get failed path={}", path, error);
            throw new A4PException("CRON_TOKEN_STORE_ERROR", "A4P cron intent token store unavailable", error);
        }
        Map<String, Object> token = parse(encoded);
        if (token.isEmpty() || tokenExpired(token)) {
            removeIfUnchanged(jobId, encoded);
            return Map.of();
        }
        return token;
    }

    /**
     * Removes expired or invalid grants without touching concurrently replaced ones.
     *
     * @return number of removed entries
     */
    public synchronized int pruneExpired() {
        if (!Files.exists(path)) {
            return 0;
        }
        List<Map.Entry<String, String>> rows = new ArrayList<>();
        try (Connection connection = connect();
                PreparedStatement select = connection.prepareStatement(
                        "SELECT cron_job_id, token_json FROM cron_intent_tokens");
                ResultSet result = select.executeQuery()) {
            while (result.next()) {
                rows.add(Map.entry(result.getString(1), result.getString(2)));
            }
        } catch (SQLException error) {
            LOG.warn("cron intent token store prune failed path={}", path, error);
            return 0;
        }
        int removed = 0;
        for (Map.Entry<String, String> row : rows) {
            Map<String, Object> token = parse(row.getValue());
            if (token.isEmpty() || tokenExpired(token)) {
                removed += removeIfUnchanged(row.getKey(), row.getValue()) ? 1 : 0;
            }
        }
        return removed;
    }

    private boolean removeIfUnchanged(String cronJobId, String tokenJson) {
        try (Connection connection = connect()) {
            connection.setAutoCommit(false);
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM cron_intent_tokens WHERE cron_job_id = ? AND token_json = ?")) {
                delete.setString(1, cronJobId);
                delete.setString(2, tokenJson);
                int count = delete.executeUpdate();
                connection.commit();
                return count > 0;
            }
        } catch (SQLException error) {
            LOG.warn("cron intent token store delete failed path={}", path, error);
            return false;
        }
    }

    private Connection connect() throws SQLException {
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException error) {
            throw new SQLException("cannot create cron token store directory", error);
        }
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (Statement setup = connection.createStatement()) {
            setup.execute("PRAGMA busy_timeout = " + TIMEOUT_SECONDS * 1000);
            setup.execute("CREATE TABLE IF NOT EXISTS cron_intent_tokens ("
                    + "cron_job_id TEXT PRIMARY KEY, token_json TEXT NOT NULL, "
                    + "created_at_epoch INTEGER NOT NULL)");
            setup.execute("PRAGMA user_version = " + SCHEMA_VERSION);
        }
        return connection;
    }

    private static String json(Map<String, Object> token) {
        try {
            return com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson.MAPPER
                    .writeValueAsString(token);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new A4PException("A4P_INVALID", "token cannot be serialized", error);
        }
    }

    private static Map<String, Object> parse(String encoded) {
        try {
            return A4PJson.stringMap(com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson.MAPPER
                    .readValue(encoded, Map.class));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return Map.of();
        }
    }

    private boolean tokenExpired(Map<String, Object> token) {
        String expireAt = A4PJson.text(token.get("expireAt")).strip();
        if (expireAt.isEmpty()) {
            return true;
        }
        try {
            Instant expire = A4PIntentMandate.parseUtc(expireAt);
            return !clock.instant().isBefore(expire);
        } catch (DateTimeException error) {
            return true;
        }
    }

    /**
     * Builds a token validity summary, matching Python {@code cron_intent_authorization_summary}.
     *
     * @param token token
     * @param cronJobId cron job id
     * @return summary map, or an empty map when the token is absent
     */
    public static Map<String, Object> summary(String cronJobId, Map<String, Object> token) {
        if (token == null || token.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> intent = A4PJson.stringMap(token.get("intent"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("cronJobId", cronJobId);
        String tokenId = A4PJson.text(token.get("tokenId"));
        summary.put("tokenId", tokenId.length() > 12 ? tokenId.substring(0, 12) : tokenId);
        summary.put("actions", A4PJson.deepCopy(intent.getOrDefault("actions", List.of())));
        summary.put("expireAt", token.get("expireAt"));
        return summary;
    }
}
