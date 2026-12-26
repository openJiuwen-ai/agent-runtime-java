/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.MySQLHandler;
import com.openjiuwen.runtime.foundation.db.PostgreSQLHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.Utils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/infrastructure/db.py.
 *
 * <p>Claw Manager database handle ({@code SQLiteHandler} / {@code MySQLHandler} / {@code PostgreSQLHandler});
 * configuration comes from {@code .env} through {@link Settings}. The Python module global {@code _db_handler}
 * is held by this bean; the application also exposes the created handler as the {@link DbHandler} Spring bean
 * (see {@code App}), which is what business code should inject.
 *
 * @since 2026-12-18
 */
@Component
public class Db {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(Db.class);

    private final Settings settings;

    private final Path pkgRoot;

    private volatile DbHandler dbHandler;

    /**
     * Creates the database factory. Relative SQLite paths resolve against the working directory (Python resolves
     * them against the {@code manager_server} project directory, which is where the service is started).
     *
     * @param settings manager settings
     */
    @Autowired
    public Db(Settings settings) {
        this(settings, Path.of(System.getProperty("user.dir", ".")));
    }

    /**
     * Creates the database factory with an explicit base directory for relative SQLite paths (tests).
     *
     * @param settings manager settings
     * @param pkgRoot base directory of relative SQLite paths
     */
    public Db(Settings settings, Path pkgRoot) {
        this.settings = settings;
        this.pkgRoot = pkgRoot;
    }

    /**
     * The registered handler.
     *
     * @return the handler created by {@link #createDbHandler()}
     * @throws IllegalStateException when no handler has been created yet (Python {@code RuntimeError})
     */
    public DbHandler getDbHandler() {
        DbHandler current = dbHandler;
        if (current == null) {
            throw new IllegalStateException("Database handler is not initialized; call create_db_handler first.");
        }
        return current;
    }

    /**
     * Creates and registers the global handler from the bean's {@link Settings}.
     *
     * @return the new handler (not connected yet)
     * @throws IllegalArgumentException (Python {@code ValueError}) for an unsupported type or invalid parameters
     */
    public DbHandler createDbHandler() {
        return createDbHandler(null);
    }

    /**
     * Creates and registers the global handler according to {@code Settings} / {@code .env}.
     *
     * @param cfg settings to use; {@code null} uses the bean's settings
     * @return the new handler (not connected yet)
     * @throws IllegalArgumentException (Python {@code ValueError}) for an unsupported type or invalid parameters
     */
    public synchronized DbHandler createDbHandler(Settings cfg) {
        Settings active = cfg != null ? cfg : settings;
        String dbType = normalizedDbType(active);
        LOG.info("Using database: {}", dbType);

        DbHandler created;
        if (Utils.isSqlite(dbType)) {
            created = sqliteHandlerFromSettings(active);
        } else if (Utils.isMysql(dbType)) {
            created = mysqlHandlerFromSettings(active);
        } else if (Utils.isPostgresql(dbType)) {
            created = pgHandlerFromSettings(active);
        } else {
            throw new IllegalArgumentException(
                "Unsupported db_type: " + dbType + ". Use 'sqlite', 'mysql' or 'postgresql'.");
        }
        dbHandler = created;
        return created;
    }

    /**
     * Summary of the database configuration for startup logs (no password).
     *
     * @return summary of the bean's settings
     */
    public Map<String, Object> databaseConfigSummary() {
        return databaseConfigSummary(null);
    }

    /**
     * Summary of the database configuration for startup logs (no password).
     *
     * @param cfg settings; {@code null} uses the bean's settings
     * @return {@code db_type} + {@code sqlite_path}, or {@code db_type}/{@code host}/{@code port}/{@code database}
     */
    public Map<String, Object> databaseConfigSummary(Settings cfg) {
        Settings active = cfg != null ? cfg : settings;
        String dbType = normalizedDbType(active);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("db_type", dbType);
        if (Utils.isSqlite(dbType)) {
            result.put("sqlite_path", active.sqlitePath());
        } else {
            result.put("host", active.dbHost());
            result.put("port", active.dbPort());
            result.put("database", active.dbName());
        }
        return result;
    }

    private static String normalizedDbType(Settings active) {
        String dbType = active.dbType() == null ? "" : active.dbType().strip().toLowerCase(Locale.ROOT);
        return dbType.isEmpty() ? "sqlite" : dbType;
    }

    private SQLiteHandler sqliteHandlerFromSettings(Settings cfg) {
        String text = cfg.sqlitePath().strip();
        if (text.equals("~") || text.startsWith("~/")) {
            text = System.getProperty("user.home") + text.substring(1);
        }
        Path rawPath = Path.of(text);
        if (!rawPath.isAbsolute()) {
            rawPath = pkgRoot.resolve(rawPath);
        }
        rawPath = rawPath.toAbsolutePath().normalize();
        Path parent = rawPath.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException ex) {
                throw new UncheckedIOException("cannot create SQLite directory " + parent, ex);
            }
        }
        return new SQLiteHandler(rawPath.toString().replace('\\', '/'));
    }

    private static MySQLHandler mysqlHandlerFromSettings(Settings cfg) {
        try {
            return new MySQLHandler(
                cfg.dbHost().strip(),
                cfg.dbPort(),
                cfg.dbName().strip(),
                cfg.dbUser().strip(),
                cfg.dbPassword());
        } catch (IllegalArgumentException ex) {
            LOG.error("Invalid MySQL database configuration (MANAGER_DB_HOST/PORT/USER/PASSWORD/NAME).", ex);
            throw new IllegalArgumentException("Invalid MySQL database configuration.", ex);
        }
    }

    private static PostgreSQLHandler pgHandlerFromSettings(Settings cfg) {
        try {
            String schema = cfg.pgSchema().strip();
            return new PostgreSQLHandler(new PostgreSQLHandler.Params(
                cfg.dbHost().strip(),
                cfg.dbPort(),
                cfg.dbName().strip(),
                schema.isEmpty() ? "public" : schema,
                cfg.dbUser().strip(),
                cfg.dbPassword()));
        } catch (IllegalArgumentException ex) {
            LOG.error("Invalid PostgreSQL database configuration (CLAW_MANAGER_DB_HOST/PORT/USER/PASSWORD/NAME).",
                ex);
            throw new IllegalArgumentException("Invalid PostgreSQL database configuration.", ex);
        }
    }
}
