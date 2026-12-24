/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Verifies the environment parsing of the gateway database settings (design D1): the defaults follow the
 * Python kernel's per-type values, and an unknown type stays unusable instead of guessing.
 */
class GatewayDbSettingsTest {

    @Test
    void mysqlReadsThePythonDefaults() {
        Map<String, String> env = Map.of(
                GatewayDbSettings.TYPE_ENVIRONMENT, "mysql",
                GatewayDbSettings.HOST_ENVIRONMENT, "db.local",
                GatewayDbSettings.NAME_ENVIRONMENT, "gateway_db");
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(env::get);

        assertThat(settings.type()).isEqualTo("mysql");
        assertThat(settings.port()).isEqualTo(3306);
        assertThat(settings.user()).isEqualTo("root");
        assertThat(settings.password()).isEmpty();
        assertThat(settings.name()).isEqualTo("gateway_db");
        assertThat(settings.jdbcUrl()).isEqualTo("jdbc:mysql://db.local:3306/gateway_db");
        assertThat(settings.isUsable()).isTrue();
    }

    @Test
    void postgresqlReadsThePythonDefaultsAndPinsTheSchema() {
        Map<String, String> env = Map.of(
                GatewayDbSettings.TYPE_ENVIRONMENT, "postgresql",
                GatewayDbSettings.HOST_ENVIRONMENT, "db.local",
                GatewayDbSettings.NAME_ENVIRONMENT, "gateway_db");
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(env::get);

        assertThat(settings.type()).isEqualTo("postgresql");
        assertThat(settings.port()).isEqualTo(5432);
        assertThat(settings.user()).isEqualTo("postgres");
        assertThat(settings.schema()).isEqualTo("public");
        assertThat(settings.jdbcUrl()).isEqualTo("jdbc:postgresql://db.local:5432/gateway_db?currentSchema=public");
        assertThat(settings.isUsable()).isTrue();
    }

    @Test
    void aliasesOfTheTypesResolveTheSameWay() {
        Function<String, String> environment = key -> switch (key) {
            case GatewayDbSettings.TYPE_ENVIRONMENT -> "pg";
            case GatewayDbSettings.HOST_ENVIRONMENT -> "db.local";
            case GatewayDbSettings.NAME_ENVIRONMENT -> "gateway_db";
            default -> null;
        };
        assertThat(GatewayDbSettings.fromEnvironment(environment).type()).isEqualTo("postgresql");
        assertThat(GatewayDbSettings.fromEnvironment(environmentOf("mariadb")::get).type()).isEqualTo("mysql");
    }

    @Test
    void anUnknownTypeIsKeptAndUnusable() {
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(environmentOf("oracle")::get);

        assertThat(settings.type()).isEqualTo("oracle");
        assertThat(settings.isUsable()).isFalse();
        assertThatThrownBy(settings::jdbcUrl).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("oracle");
    }

    @Test
    void aMissingHostOrNameIsUnusable() {
        Map<String, String> missingHost = new HashMap<>(environmentOf("mysql"));
        missingHost.remove(GatewayDbSettings.HOST_ENVIRONMENT);
        assertThat(GatewayDbSettings.fromEnvironment(missingHost::get).isUsable()).isFalse();

        Map<String, String> missingName = new HashMap<>(environmentOf("mysql"));
        missingName.remove(GatewayDbSettings.NAME_ENVIRONMENT);
        assertThat(GatewayDbSettings.fromEnvironment(missingName::get).isUsable()).isFalse();
    }

    @Test
    void thePortIsReadWhenItParses() {
        Map<String, String> env = new HashMap<>(environmentOf("mysql"));
        env.put(GatewayDbSettings.PORT_ENVIRONMENT, "3307");
        assertThat(GatewayDbSettings.fromEnvironment(env::get).port()).isEqualTo(3307);

        env.put(GatewayDbSettings.PORT_ENVIRONMENT, "not-a-number");
        assertThat(GatewayDbSettings.fromEnvironment(env::get).port()).isEqualTo(3306);
    }

    @Test
    void valuesAreStrippedBeforeUse() {
        Map<String, String> env = new HashMap<>(environmentOf(" mysql "));
        env.put(GatewayDbSettings.HOST_ENVIRONMENT, " db.local ");
        assertThat(GatewayDbSettings.fromEnvironment(env::get).jdbcUrl())
                .isEqualTo("jdbc:mysql://db.local:3306/gateway_db");
    }

    @Test
    void aMissingTypeIsUnusableAndItsUrlIsRefused() {
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(key -> null);

        assertThat(settings.isUsable()).isFalse();
        assertThatThrownBy(settings::jdbcUrl).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sqliteUsesTheSharedLiteFileWithoutNetworkCredentials() {
        String file = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "gateway.db")
                .toAbsolutePath().toString();
        Map<String, String> env = Map.of(GatewayDbSettings.TYPE_ENVIRONMENT, "sqlite",
                GatewayDbSettings.SQLITE_PATH_ENVIRONMENT, file);
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(env::get);

        assertThat(settings.isUsable()).isTrue();
        assertThat(settings.isSqlite()).isTrue();
        assertThat(settings.host()).isEmpty();
        assertThat(settings.name()).isEmpty();
        assertThat(settings.jdbcUrl()).isEqualTo("jdbc:sqlite:" + settings.sqlitePath());
        assertThat(settings.toString()).doesNotContain(file.replace("gateway.db", "secret"));
    }

    @Test
    void sqliteRejectsMissingOrInMemoryFiles() {
        assertThat(GatewayDbSettings.fromEnvironment(environmentOf("sqlite")::get).isUsable()).isFalse();
        Map<String, String> env = Map.of(GatewayDbSettings.TYPE_ENVIRONMENT, "sqlite",
                GatewayDbSettings.SQLITE_PATH_ENVIRONMENT, ":memory:");
        assertThat(GatewayDbSettings.fromEnvironment(env::get).isUsable()).isFalse();
    }

    private static Map<String, String> environmentOf(String type) {
        Map<String, String> env = new HashMap<>();
        env.put(GatewayDbSettings.TYPE_ENVIRONMENT, type);
        env.put(GatewayDbSettings.HOST_ENVIRONMENT, "db.local");
        env.put(GatewayDbSettings.NAME_ENVIRONMENT, "gateway_db");
        return env;
    }
}
