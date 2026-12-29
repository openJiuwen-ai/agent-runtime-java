/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.Locale;
import java.util.Set;

/**
 * Port of foundation/db/utils.py.
 *
 * <p>Shared database helpers. Currently provides db-type predicates ({@code isSqlite} / {@code isMysql} /
 * {@code isPostgresql} / {@code isGaussdb}) that replace scattered checks such as {@code db_type == "sqlite"} or
 * {@code in {"postgresql", "postgres", "pg"}}, so alias sets cannot drift apart. Further shared database helpers
 * belong here as well.
 *
 * @since 2026-12-18
 */
public final class Utils {
    private static final Set<String> SQLITE = Set.of("sqlite");
    private static final Set<String> MYSQL = Set.of("mysql", "mariadb");
    private static final Set<String> POSTGRESQL = Set.of("postgresql", "postgres", "pg");
    private static final Set<String> GAUSSDB = Set.of("gaussdb", "opengauss");

    private Utils() {
    }

    private static String normalize(String dbType) {
        return (dbType == null ? "" : dbType).strip().toLowerCase(Locale.ROOT);
    }

    /**
     * SQLite db type check.
     *
     * @param dbType configured type (null tolerated)
     * @return true for "sqlite"
     */
    public static boolean isSqlite(String dbType) {
        return SQLITE.contains(normalize(dbType));
    }

    /**
     * MySQL / MariaDB db type check.
     *
     * @param dbType configured type (null tolerated)
     * @return true for "mysql" or "mariadb"
     */
    public static boolean isMysql(String dbType) {
        return MYSQL.contains(normalize(dbType));
    }

    /**
     * PostgreSQL db type check.
     *
     * @param dbType configured type (null tolerated)
     * @return true for "postgresql", "postgres" or "pg"
     */
    public static boolean isPostgresql(String dbType) {
        return POSTGRESQL.contains(normalize(dbType));
    }

    /**
     * GaussDB / openGauss db type check.
     *
     * @param dbType configured type (null tolerated)
     * @return true for "gaussdb" or "opengauss"
     */
    public static boolean isGaussdb(String dbType) {
        return GAUSSDB.contains(normalize(dbType));
    }
}
