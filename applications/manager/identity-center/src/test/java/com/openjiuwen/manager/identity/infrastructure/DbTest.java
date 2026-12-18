/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Tests for {@link Db} (port of identity_center/infrastructure/db.py).
 *
 * @since 2026-12-18
 */
class DbTest {
    @TempDir
    Path tmp;

    @Test
    void getDbHandler_beforeCreate_raises() {
        // Given
        Db db = new Db(Settings.of(Map.of()));

        // When / Then
        assertThatThrownBy(db::getDbHandler)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Database handler is not initialized; call create_db_handler first.");
    }

    @Test
    void createDbHandler_sqliteAbsolutePath_createsParentAndRemembersHandler() {
        // Given: a SQLite path whose parent does not exist yet
        Path file = tmp.resolve("nested/dir/identity.db");
        Db db = new Db(Settings.of(Map.of("IDENTITY_DB_TYPE", " SQLite ", "IDENTITY_SQLITE_PATH", file + " ")));

        // When
        SQLAlchemyHandler handler = db.createDbHandler();

        // Then
        assertThat(handler).isInstanceOf(SQLiteHandler.class);
        assertThat(Files.isDirectory(file.getParent())).isTrue();
        assertThat(db.getDbHandler()).isSameAs(handler);
    }

    @Test
    void createDbHandler_emptyType_defaultsToSqlite() {
        // Given
        Settings settings = Settings.of(Map.of("IDENTITY_DB_TYPE", "", "IDENTITY_SQLITE_PATH",
                tmp.resolve("a.db").toString()));

        // When / Then
        assertThat(new Db(settings).createDbHandler()).isInstanceOf(SQLiteHandler.class);
    }

    @Test
    void createDbHandler_unsupportedType_raises() {
        // Given
        Db db = new Db(Settings.of(Map.of("IDENTITY_DB_TYPE", "Oracle")));

        // When / Then
        assertThatThrownBy(db::createDbHandler)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported db_type: oracle. Use sqlite/mysql/postgresql.");
    }

    @Test
    void databaseConfigSummary_sqlite_reportsConfiguredPath() {
        // Given
        Db db = new Db(Settings.of(Map.of()));

        // When / Then: no secrets, the configured (unresolved) path
        assertThat(db.databaseConfigSummary()).containsExactly(
                Map.entry("db_type", "sqlite"), Map.entry("sqlite_path", "identity.db"));
    }

    @Test
    void databaseConfigSummary_mysql_reportsHostPortDatabaseWithoutPassword() {
        // Given
        Settings settings = Settings.of(Map.of("IDENTITY_DB_TYPE", "MySQL", "IDENTITY_DB_HOST", "db",
                "IDENTITY_DB_PASSWORD", "secret"));

        // When
        Map<String, Object> summary = new Db(Settings.of(Map.of())).databaseConfigSummary(settings);

        // Then
        assertThat(summary).containsExactly(Map.entry("db_type", "mysql"), Map.entry("host", "db"),
                Map.entry("port", 3306), Map.entry("database", "identity"));
    }
}
