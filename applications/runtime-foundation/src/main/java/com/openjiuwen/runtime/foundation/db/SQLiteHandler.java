/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/db/sqlite_handler.py {@code SQLiteHandler} (SQLite database handle).
 *
 * <p>Requires the {@code org.xerial:sqlite-jdbc} driver at runtime.
 *
 * @since 2026-12-18
 */
public class SQLiteHandler extends SQLAlchemyHandler {
    /** Default database file. */
    public static final String DEFAULT_DB_PATH = "deployment_service.db";

    private static final Logger LOG = LoggerFactory.getLogger(SQLiteHandler.class);

    private final String dbPath;

    /**
     * Handler on the default database file {@value #DEFAULT_DB_PATH}.
     */
    public SQLiteHandler() {
        this(DEFAULT_DB_PATH);
    }

    /**
     * Handler on a database file ({@code ":memory:"} for an in-memory database).
     *
     * @param dbPath database file path
     */
    public SQLiteHandler(String dbPath) {
        super("jdbc:sqlite:" + dbPath);
        this.dbPath = dbPath;
    }

    /**
     * Database file path.
     *
     * @return path as configured
     */
    public String getDbPath() {
        return dbPath;
    }

    /**
     * Prepares the SQLite database path (skipped when it exists, otherwise the parent directory is created).
     */
    @Override
    public void initDatabase() {
        if (dbPath == null || dbPath.isEmpty() || ":memory:".equals(dbPath)) {
            return;
        }
        Path path = Paths.get(dbPath);
        if (Files.exists(path)) {
            LOG.debug("SQLite database already exists: path={}", dbPath);
            return;
        }
        Path parent = path.toAbsolutePath().getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare SQLite database directory", e);
        }
        LOG.info("SQLite database path prepared: path={}", dbPath);
    }
}
