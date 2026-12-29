/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests of {@link Db} (manager_server/infrastructure/db.py): handler selection, SQLite path resolution and the
 * startup summary.
 *
 * @since 2026-12-18
 */
class DbTest {
    @Test
    void getDbHandler_beforeCreate_throws() {
        // Given
        Db db = new Db(Settings.of(Map.of()));

        // When / Then
        assertThatThrownBy(db::getDbHandler)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Database handler is not initialized; call create_db_handler first.");
    }

    @Test
    void createDbHandler_relativeSqlitePath_resolvedUnderPackageRootAndRegistered(@TempDir Path root) {
        // Given
        Db db = new Db(Settings.of(Map.of("MANAGER_SQLITE_PATH", " data/sub/manager.db ")), root);

        // When
        DbHandler handler = db.createDbHandler();

        // Then
        assertThat(handler).isInstanceOf(SQLiteHandler.class);
        Path expected = root.toAbsolutePath().normalize().resolve("data/sub/manager.db");
        assertThat(((SQLiteHandler) handler).getDbPath()).isEqualTo(expected.toString());
        assertThat(Files.isDirectory(expected.getParent())).isTrue();
        assertThat(db.getDbHandler()).isSameAs(handler);
    }

    @Test
    void createDbHandler_blankType_defaultsToSqlite(@TempDir Path root) {
        // Given: an all-blank db_type falls back to sqlite (``str(db_type or "").strip().lower() or "sqlite"``)
        Db db = new Db(Settings.of(Map.of("MANAGER_DB_TYPE", "  ")), root);

        // When / Then
        assertThat(db.createDbHandler()).isInstanceOf(SQLiteHandler.class);
        assertThat(db.databaseConfigSummary()).containsEntry("db_type", "sqlite");
    }

    @Test
    void createDbHandler_unsupportedType_throws(@TempDir Path root) {
        // Given
        Db db = new Db(Settings.of(Map.of("MANAGER_DB_TYPE", "Oracle")), root);

        // When / Then
        assertThatThrownBy(db::createDbHandler)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported db_type: oracle. Use 'sqlite', 'mysql' or 'postgresql'.");
    }

    @Test
    void databaseConfigSummary_sqliteAndServer_shapes() {
        // Given
        Db sqlite = new Db(Settings.of(Map.of("MANAGER_SQLITE_PATH", "x.db")));
        Db mysql = new Db(Settings.of(Map.of("MANAGER_DB_TYPE", "MySQL", "MANAGER_DB_HOST", "db", "MANAGER_DB_PORT",
            "3307", "MANAGER_DB_NAME", "mgr")));

        // When / Then
        assertThat(sqlite.databaseConfigSummary()).containsExactly(Map.entry("db_type", "sqlite"),
            Map.entry("sqlite_path", "x.db"));
        assertThat(mysql.databaseConfigSummary()).containsExactly(Map.entry("db_type", "mysql"),
            Map.entry("host", "db"), Map.entry("port", 3307), Map.entry("database", "mgr"));
    }
}
