/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Shared JDBC time and database-dialect helpers for the Python-compatible
 * enterprise cron tables.
 *
 * <p>Python stores SQLite datetimes as SQLAlchemy's naive UTC text format
 * ({@code yyyy-MM-dd HH:mm:ss.SSSSSS}). Matching that exact text form is
 * required for the conditional claim {@code next_run_at = fire_at} to hit
 * rows created by either implementation.</p>
 *
 * @since 0.1.6
 */
final class JdbcTemporalSupport {
    private static final DateTimeFormatter SQLITE_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.ROOT);

    private JdbcTemporalSupport() {
    }

    /**
     * Returns whether the connection targets SQLite.
     *
     * @param connection JDBC connection
     * @return true for SQLite
     * @throws SQLException metadata lookup failed
     */
    static boolean isSqlite(Connection connection) throws SQLException {
        return productContains(connection, "sqlite");
    }

    /**
     * Returns whether the connection targets PostgreSQL.
     *
     * @param connection JDBC connection
     * @return true for PostgreSQL
     * @throws SQLException metadata lookup failed
     */
    static boolean isPostgres(Connection connection) throws SQLException {
        return productContains(connection, "postgresql");
    }

    /**
     * Binds an instant using the dialect's Python-compatible storage form.
     *
     * @param connection JDBC connection
     * @param statement prepared statement
     * @param index parameter index
     * @param instant UTC instant, nullable
     * @throws SQLException bind failed
     */
    static void setInstant(Connection connection, PreparedStatement statement, int index, Instant instant)
            throws SQLException {
        if (instant == null) {
            statement.setNull(index, Types.TIMESTAMP);
            return;
        }
        LocalDateTime utc = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        if (isSqlite(connection)) {
            statement.setString(index, SQLITE_DATETIME.format(utc));
            return;
        }
        statement.setObject(index, utc);
    }

    /**
     * Reads a datetime column stored either as SQLite text or JDBC timestamp.
     *
     * @param resultSet result set
     * @param column column name
     * @return UTC instant, or null when the column is null
     * @throws SQLException read failed
     */
    static Instant getInstant(ResultSet resultSet, String column) throws SQLException {
        String raw = resultSet.getString(column);
        Instant result = null;
        if (raw != null && !raw.isBlank()) {
            result = parseInstant(raw);
        }
        return result;
    }

    /**
     * Parses Python/SQLite/PostgreSQL/ISO datetime text as UTC.
     *
     * @param raw datetime text
     * @return UTC instant
     */
    static Instant parseInstant(String raw) {
        String trimmed = raw.trim();
        String normalized = trimmed.replace(' ', 'T');
        try {
            return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // Fall through to offset-aware formats.
        }
        try {
            return OffsetDateTime.parse(normalized).toInstant();
        } catch (DateTimeParseException ignored) {
            // Fall through to zone-aware formats.
        }
        try {
            return ZonedDateTime.parse(normalized).toInstant();
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("unsupported datetime value: " + raw, exception);
        }
    }

    /**
     * Formats an instant in SQLite's Python-compatible UTC text form.
     *
     * @param instant instant
     * @return formatted text
     */
    static String formatSqlite(Instant instant) {
        return SQLITE_DATETIME.format(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static boolean productContains(Connection connection, String needle) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        return product != null && product.toLowerCase(Locale.ROOT).contains(needle);
    }
}
