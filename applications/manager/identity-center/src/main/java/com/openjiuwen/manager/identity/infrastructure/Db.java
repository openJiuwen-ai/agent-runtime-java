/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.MySQLHandler;
import com.openjiuwen.runtime.foundation.db.PostgreSQLHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.Utils;

/**
 * Port of identity_center/infrastructure/db.py.
 *
 * <p>Database handle of the identity service (SQLite / MySQL / PostgreSQL); configuration comes from
 * {@code .env} ({@code IDENTITY_*}). The identity database is physically separate from the claw_manager management
 * database. It goes through the foundation DBHandler abstraction: SQLite first for functionality, switching to
 * MySQL/PostgreSQL later only changes {@code .env}, not business code.
 *
 * <p>The handler created from the settings is also exposed as the Spring bean {@code dbHandler} (type
 * {@link SQLAlchemyHandler}, so it can be injected as {@link DbHandler} too). The application lifecycle
 * ({@code App}) connects it at startup and disconnects it at shutdown, so Spring does not call any destroy method.
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class Db {
    private static final Logger LOG = LoggerFactory.getLogger(Db.class);

    /**
     * Base directory for relative SQLite paths. Python resolves them against the identity_center application
     * directory; the packaged Java service resolves them against the working directory.
     */
    private static final Path PKG_ROOT = Path.of(System.getProperty("user.dir"));

    private final Settings settings;
    private volatile SQLAlchemyHandler dbHandler;

    /**
     * Creates the database configuration.
     *
     * @param settings identity settings
     */
    public Db(Settings settings) {
        this.settings = settings;
    }

    /**
     * The identity database handler bean (Python {@code create_db_handler()} called in the app lifespan).
     *
     * @return handler created from the settings
     */
    @Bean(name = "dbHandler", destroyMethod = "")
    public SQLAlchemyHandler dbHandler() {
        return createDbHandler();
    }

    /**
     * Returns the handler created by {@link #createDbHandler()}.
     *
     * @return handler
     * @throws IllegalStateException when no handler has been created yet
     */
    public DbHandler getDbHandler() {
        SQLAlchemyHandler handler = dbHandler;
        if (handler == null) {
            throw new IllegalStateException("Database handler is not initialized; call create_db_handler first.");
        }
        return handler;
    }

    /**
     * Creates the handler from the application settings and remembers it for {@link #getDbHandler()}.
     *
     * @return handler
     */
    public SQLAlchemyHandler createDbHandler() {
        return createDbHandler(null);
    }

    /**
     * Creates the handler from the given settings (the application settings when {@code cfg} is null) and
     * remembers it for {@link #getDbHandler()}.
     *
     * @param cfg settings, or null for the application settings
     * @return handler
     * @throws IllegalArgumentException for an unsupported db type or an invalid MySQL/PostgreSQL configuration
     */
    public SQLAlchemyHandler createDbHandler(Settings cfg) {
        Settings active = cfg == null ? settings : cfg;
        String dbType = normalizedDbType(active);
        LOG.info("Using identity database: {}", dbType);
        SQLAlchemyHandler handler;
        if (Utils.isSqlite(dbType)) {
            handler = sqliteHandlerFromSettings(active);
        } else if (Utils.isMysql(dbType)) {
            handler = mysqlHandlerFromSettings(active);
        } else if (Utils.isPostgresql(dbType)) {
            handler = pgHandlerFromSettings(active);
        } else {
            throw new IllegalArgumentException("Unsupported db_type: " + dbType + ". Use sqlite/mysql/postgresql.");
        }
        dbHandler = handler;
        return handler;
    }

    /**
     * Non-secret summary of the database configuration of the application settings (logged at startup).
     *
     * @return summary map
     */
    public Map<String, Object> databaseConfigSummary() {
        return databaseConfigSummary(null);
    }

    /**
     * Non-secret summary of the database configuration.
     *
     * @param cfg settings, or null for the application settings
     * @return {@code db_type} and {@code sqlite_path}, or {@code db_type}, {@code host}, {@code port},
     *     {@code database}
     */
    public Map<String, Object> databaseConfigSummary(Settings cfg) {
        Settings active = cfg == null ? settings : cfg;
        String dbType = normalizedDbType(active);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("db_type", dbType);
        if (Utils.isSqlite(dbType)) {
            out.put("sqlite_path", active.sqlitePath());
            return out;
        }
        out.put("host", active.dbHost());
        out.put("port", active.dbPort());
        out.put("database", active.dbName());
        return out;
    }

    private static String normalizedDbType(Settings cfg) {
        String dbType = cfg.dbType() == null ? "" : cfg.dbType().strip().toLowerCase(Locale.ROOT);
        return dbType.isEmpty() ? "sqlite" : dbType;
    }

    private static SQLiteHandler sqliteHandlerFromSettings(Settings cfg) {
        Path rawPath = expandUser(cfg.sqlitePath().strip());
        rawPath = rawPath.isAbsolute()
                ? rawPath.toAbsolutePath().normalize()
                : PKG_ROOT.resolve(rawPath).toAbsolutePath().normalize();
        Path parent = rawPath.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException exc) {
                throw new UncheckedIOException("cannot create SQLite directory " + parent, exc);
            }
        }
        return new SQLiteHandler(rawPath.toString().replace('\\', '/'));
    }

    private static Path expandUser(String path) {
        if (path.equals("~") || path.startsWith("~/")) {
            return Path.of(System.getProperty("user.home") + path.substring(1));
        }
        return Path.of(path);
    }

    private static MySQLHandler mysqlHandlerFromSettings(Settings cfg) {
        try {
            return new MySQLHandler(cfg.dbHost().strip(), cfg.dbPort(), cfg.dbName().strip(), cfg.dbUser().strip(),
                    cfg.dbPassword());
        } catch (IllegalArgumentException exc) {
            LOG.error("Invalid MySQL config (IDENTITY_DB_*).", exc);
            throw new IllegalArgumentException("Invalid MySQL database configuration.", exc);
        }
    }

    private static PostgreSQLHandler pgHandlerFromSettings(Settings cfg) {
        try {
            String schema = cfg.pgSchema().strip();
            return new PostgreSQLHandler(new PostgreSQLHandler.Params(cfg.dbHost().strip(), cfg.dbPort(),
                    cfg.dbName().strip(), schema.isEmpty() ? "public" : schema, cfg.dbUser().strip(),
                    cfg.dbPassword()));
        } catch (IllegalArgumentException exc) {
            LOG.error("Invalid PostgreSQL config (IDENTITY_DB_*).", exc);
            throw new IllegalArgumentException("Invalid PostgreSQL database configuration.", exc);
        }
    }
}
