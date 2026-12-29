/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db.dialects;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of foundation/db/dialects/gaussdb_asyncgaussdb.py.
 *
 * <p>Python registers a SQLAlchemy dialect ({@code gaussdb+async_gaussdb}, {@code opengauss+async_gaussdb},
 * {@code postgresql+async_gaussdb}) that reuses the asyncpg PostgreSQL dialect with the async-gaussdb driver. With
 * JDBC there is no dialect registry: the openGauss / GaussDB JDBC driver registers itself and the handler applies
 * PostgreSQL SQL rules. What remains is the driver presence check (with the install hint) and the server version
 * mapping.
 *
 * @since 2026-12-18
 */
public final class GaussdbAsyncgaussdb {
    /** Installation hint raised when the driver is missing. */
    public static final String DRIVER_INSTALL_HINT =
            "RUNTIME_DB_TYPE is set to gaussdb/opengauss, but the GaussDB/openGauss JDBC driver is not installed. "
                    + "Add org.opengauss:opengauss-jdbc (or the Huawei GaussDB JDBC driver) to the classpath.";

    private static final String OPENGAUSS_DRIVER = "org.opengauss.Driver";
    private static final String GAUSSDB_DRIVER = "com.huawei.gaussdb.jdbc.Driver";
    private static final Pattern VERSION_RE = Pattern.compile("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?");

    /** GaussDB kernel versions at or above this major are not PostgreSQL majors. */
    private static final int GAUSS_KERNEL_MAJOR_FLOOR = 100;
    private static final int PG_COMPAT_MAJOR = 11;

    private GaussdbAsyncgaussdb() {
    }

    private static boolean isLoadable(String className) {
        try {
            Class.forName(className, false, GaussdbAsyncgaussdb.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /**
     * Fails with {@link #DRIVER_INSTALL_HINT} when no GaussDB/openGauss JDBC driver is on the classpath.
     *
     * @throws IllegalStateException when the driver is missing
     */
    public static void ensureAsyncGaussdbInstalled() {
        if (!isLoadable(OPENGAUSS_DRIVER) && !isLoadable(GAUSSDB_DRIVER)) {
            throw new IllegalStateException(DRIVER_INSTALL_HINT);
        }
    }

    /**
     * Dialect registration: nothing to register for JDBC (the driver self-registers via the ServiceLoader).
     */
    public static void ensureGaussdbDialectRegistered() {
        ensureAsyncGaussdbInstalled();
    }

    /**
     * JDBC URL prefix of the available driver.
     *
     * @return {@code jdbc:opengauss://} or {@code jdbc:gaussdb://}
     */
    public static String jdbcUrlPrefix() {
        return isLoadable(OPENGAUSS_DRIVER) ? "jdbc:opengauss://" : "jdbc:gaussdb://";
    }

    /**
     * Server version info as advertised to the PostgreSQL rules (Python {@code _get_server_version_info}).
     *
     * <p>GaussDB kernel versions are not PostgreSQL major versions. Exposing values like 505.x would enable
     * reflection SQL expecting pg_catalog columns (e.g. pg_attribute.attgenerated) that some GaussDB/openGauss
     * variants lack, so a conservative PG compatibility level (11, 0) is advertised.
     *
     * @param versionString result of {@code select pg_catalog.version()}
     * @return version tuple, or empty when no version number is found
     */
    public static Optional<List<Integer>> serverVersionInfo(String versionString) {
        Matcher m = VERSION_RE.matcher(versionString == null ? "" : versionString);
        if (!m.find()) {
            return Optional.empty();
        }
        int major = Integer.parseInt(m.group(1));
        if (major >= GAUSS_KERNEL_MAJOR_FLOOR) {
            return Optional.of(List.of(PG_COMPAT_MAJOR, 0));
        }
        List<Integer> out = new ArrayList<>();
        for (int g = 1; g <= 3; g++) {
            if (m.group(g) != null) {
                out.add(Integer.parseInt(m.group(g)));
            }
        }
        return Optional.of(out);
    }
}
