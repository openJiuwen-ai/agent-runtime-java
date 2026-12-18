/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.runtime.foundation.db.dialects.GaussdbAsyncgaussdb;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Port of foundation/tests/unit_tests/test_gaussdb_support.py (the JDBC-relevant cases).
 *
 * @since 2026-12-18
 */
class GaussDBSupportTest {
    @Test
    void serverVersionInfo_realGaussdbKernelVersion_advertisesPg11() {
        // Given
        String version = "gaussdb (GaussDB Kernel 505.2.1.SPC0600 build 2aa20d4e) compiled at 2025-05-31 22:48:04 "
                + "commit 10460 last mr 23863 release";

        // When / Then
        assertThat(GaussdbAsyncgaussdb.serverVersionInfo(version)).contains(List.of(11, 0));
    }

    @Test
    void constructor_driverMissing_raisesInstallHint() {
        // Given: no GaussDB/openGauss JDBC driver on the test classpath

        // When / Then
        assertThatThrownBy(() -> new GaussDBHandler("127.0.0.1", "5432", "runtime_db", "gauss_user", "p@ss"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GaussDB/openGauss JDBC driver");
    }

    @Test
    void utils_dbTypeAliases_areRecognised() {
        // Given / When / Then
        assertThat(Utils.isGaussdb(" OpenGauss ")).isTrue();
        assertThat(Utils.isPostgresql("pg")).isTrue();
        assertThat(Utils.isMysql("MariaDB")).isTrue();
        assertThat(Utils.isSqlite(null)).isFalse();
    }
}
