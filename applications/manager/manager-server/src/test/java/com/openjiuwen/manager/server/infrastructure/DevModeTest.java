/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of the dev-mode cases of manager_server/tests/unit_tests/manager/test_local_offline_mode.py
 * ({@code offline_dev_enabled}).
 *
 * @since 2026-12-18
 */
class DevModeTest {
    private static Map<String, String> offlineEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("MANAGER_DEV_OFFLINE", "true");
        env.put("MANAGER_LOCAL_DEV", "true");
        env.put("MANAGER_REST_HOST", "127.0.0.1");
        env.put("MANAGER_DB_TYPE", "sqlite");
        return env;
    }

    @Test
    void offlineDevEnabled_defaults_isOptIn() {
        // Given: no environment at all
        Settings settings = Settings.of(Map.of());

        // When / Then
        assertThat(settings.devOffline()).isFalse();
        assertThat(settings.localDev()).isFalse();
        assertThat(new DevMode(settings).offlineDevEnabled()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1", "localhost"})
    void offlineDevEnabled_loopbackSqliteLauncher_isEnabled(String host) {
        // Given
        Map<String, String> env = offlineEnv();
        env.put("MANAGER_REST_HOST", host);

        // When / Then
        assertThat(new DevMode(Settings.of(env)).offlineDevEnabled()).isTrue();
    }

    @Test
    void offlineDevEnabled_upperCaseSqlite_isEnabled() {
        // Given: db_type is compared case-insensitively
        Map<String, String> env = offlineEnv();
        env.put("MANAGER_DB_TYPE", "SQLite");

        // When / Then
        assertThat(new DevMode(Settings.of(env)).offlineDevEnabled()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"MANAGER_LOCAL_DEV,false", "MANAGER_REST_HOST,0.0.0.0", "MANAGER_DB_TYPE,postgres"})
    void offlineDevEnabled_missingLocalGuard_throws(String name, String value) {
        // Given
        Map<String, String> env = offlineEnv();
        env.put(name, value);
        DevMode devMode = new DevMode(Settings.of(env));

        // When / Then
        assertThatThrownBy(devMode::offlineDevEnabled)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("MANAGER_DEV_OFFLINE requires the local development launcher, "
                + "a loopback MANAGER_REST_HOST and SQLite.");
    }
}
