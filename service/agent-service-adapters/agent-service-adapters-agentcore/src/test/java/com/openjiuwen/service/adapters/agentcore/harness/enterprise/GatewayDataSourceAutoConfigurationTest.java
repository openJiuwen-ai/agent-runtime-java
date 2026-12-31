/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import javax.sql.DataSource;

/**
 * Verifies the shared HikariCP gateway data source: it is created only for the enterprise edition with
 * usable {@code GATEWAY_DB_*} settings, yields to a host-provided bean, and applies the SQLite pragma.
 */
class GatewayDataSourceAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GatewayDataSourceAutoConfiguration.class))
            .withPropertyValues("openjiuwen.agent-server.edition=enterprise",
                    "GATEWAY_DB_TYPE=mysql", "GATEWAY_DB_HOST=db.local", "GATEWAY_DB_NAME=gateway_db");

    @Test
    void enterpriseWithMysql_createsLazyHikariDataSource() {
        runner.run(context -> {
            assertThat(context.getStartupFailure()).isNull();
            Map<String, DataSource> pools = context.getBeansOfType(DataSource.class);
            assertThat(pools).hasSize(1);
            DataSource selected = pools.get(GatewayDataSourceAutoConfiguration.GATEWAY_DATA_SOURCE_BEAN);
            assertThat(selected).isInstanceOf(HikariDataSource.class);
            HikariDataSource dataSource = (HikariDataSource) selected;
            assertThat(dataSource.getJdbcUrl()).isEqualTo("jdbc:mysql://db.local:3306/gateway_db");
            assertThat(dataSource.getUsername()).isEqualTo("root");
            assertThat(dataSource.getMaximumPoolSize()).isEqualTo(
                    GatewayDataSourceAutoConfiguration.DEFAULT_MAX_POOL_SIZE);
            assertThat(dataSource.getMinimumIdle()).isZero();
            assertThat(dataSource.getConnectionTimeout())
                    .isEqualTo(GatewayDataSourceAutoConfiguration.CONNECTION_TIMEOUT_MS);
            assertThat(dataSource.getPoolName()).isEqualTo("gateway");
        });
    }

    @Test
    void configuredPoolSize_isApplied() {
        runner.withPropertyValues("openjiuwen.agent-server.gateway-pool-size=3").run(context -> {
            HikariDataSource dataSource = context.getBean(
                    GatewayDataSourceAutoConfiguration.GATEWAY_DATA_SOURCE_BEAN, HikariDataSource.class);
            assertThat(dataSource.getMaximumPoolSize()).isEqualTo(3);
        });
    }

    @Test
    void personalEdition_createsNoDataSource() {
        runner.withPropertyValues("openjiuwen.agent-server.edition=personal").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(DataSource.class);
        });
    }

    @Test
    void enterpriseWithoutGatewayDatabase_createsNoDataSource() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GatewayDataSourceAutoConfiguration.class))
                .withPropertyValues("openjiuwen.agent-server.edition=enterprise")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSource.class);
                });
    }

    @Test
    void hostProvidedDataSource_winsOverBuiltInBean() {
        runner.withUserConfiguration(HostDataSourceConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DataSource.class);
            assertThat(context.getBean(DataSource.class)).isInstanceOf(JdbcDataSource.class);
        });
    }

    @Test
    void sqliteDatabase_appliesBusyTimeoutPragma(@TempDir Path directory) throws Exception {
        Path database = directory.resolve("gateway.db");
        String sqlitePath = database.toAbsolutePath().toString().replace('\\', '/');
        runner.withPropertyValues("GATEWAY_DB_TYPE=sqlite", "GATEWAY_SQLITE_PATH=" + sqlitePath).run(context -> {
            assertThat(context).hasNotFailed();
            HikariDataSource dataSource = context.getBean(
                    GatewayDataSourceAutoConfiguration.GATEWAY_DATA_SOURCE_BEAN, HikariDataSource.class);
            assertThat(dataSource.getJdbcUrl()).endsWith("gateway.db");
            assertThat(dataSource.getUsername()).isNull();
            try (Connection connection = dataSource.getConnection();
                    Statement statement = connection.createStatement();
                    ResultSet result = statement.executeQuery("PRAGMA busy_timeout")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(5000);
            }
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class HostDataSourceConfiguration {
        @Bean
        DataSource dataSource() {
            JdbcDataSource dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:host-gateway;DB_CLOSE_DELAY=-1");
            return dataSource;
        }
    }
}
