/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayDbSettings;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import javax.sql.DataSource;

/**
 * Provides the shared HikariCP {@link DataSource} of the enterprise gateway database.
 *
 * <p>The bean is created only for the enterprise edition when {@code GATEWAY_DB_*} names a usable database
 * (SQLite, MySQL/MariaDB or PostgreSQL). The cron JDBC repositories, which require a {@code DataSource}
 * bean, then bind to this pool; a host application can override it with its own {@code DataSource} bean.
 * The personal edition creates no bean, so the cron module keeps its file store.</p>
 *
 * @since 0.1.7
 */
@AutoConfiguration(beforeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "com.openjiuwen.runtime.cron.GatewayCronAutoConfiguration"
})
@ConditionalOnClass({DataSource.class, HikariDataSource.class})
@Conditional(GatewayDataSourceAutoConfiguration.GatewayDatabaseCondition.class)
public class GatewayDataSourceAutoConfiguration {
    /** Bean name of the shared gateway data source. */
    public static final String GATEWAY_DATA_SOURCE_BEAN = "gatewayDataSource";

    /** Property sizing the gateway connection pool. */
    public static final String POOL_SIZE_PROPERTY = "openjiuwen.agent-server.gateway-pool-size";

    /** Connections the pool holds when the deployment does not say. */
    public static final int DEFAULT_MAX_POOL_SIZE = 8;

    /** How long a borrower waits for a connection before failing. */
    static final long CONNECTION_TIMEOUT_MS = 10_000L;

    /** SQLite pragma applied to every pooled connection; WAL is persisted in the database file. */
    static final String SQLITE_INIT_SQL = "PRAGMA busy_timeout=5000";

    private static final String POOL_NAME = "gateway";

    /**
     * Creates the configuration.
     */
    public GatewayDataSourceAutoConfiguration() {
    }

    /**
     * Provides the shared pooled data source of the enterprise gateway database.
     *
     * @param environment environment naming the gateway database and the pool size
     * @return the HikariCP data source
     * @throws IllegalStateException when the gateway database settings are unusable
     */
    @Bean(name = GATEWAY_DATA_SOURCE_BEAN, destroyMethod = "close")
    @ConditionalOnMissingBean(DataSource.class)
    public HikariDataSource gatewayDataSource(Environment environment) {
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(environment::getProperty);
        if (!settings.isUsable()) {
            throw new IllegalStateException("enterprise edition requires a usable gateway database configuration, "
                    + "got: " + settings);
        }
        int maxPoolSize = environment.getProperty(POOL_SIZE_PROPERTY, Integer.class, DEFAULT_MAX_POOL_SIZE);
        return createDataSource(settings, maxPoolSize);
    }

    /**
     * Builds a lazy HikariCP data source from the gateway database settings.
     *
     * @param settings usable connection settings
     * @param maxPoolSize maximum number of pooled connections
     * @return the data source, which opens connections on demand
     */
    static HikariDataSource createDataSource(GatewayDbSettings settings, int maxPoolSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(POOL_NAME);
        config.setJdbcUrl(settings.jdbcUrl());
        if (settings.isSqlite()) {
            config.setConnectionInitSql(SQLITE_INIT_SQL);
        } else {
            config.setUsername(settings.user());
            config.setPassword(settings.password());
        }
        config.setMaximumPoolSize(Math.max(1, maxPoolSize));
        config.setMinimumIdle(0);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        // Keep the lazy-open behavior of the existing gateway pool: startup does not require a reachable database.
        config.setInitializationFailTimeout(-1L);
        return new HikariDataSource(config);
    }

    /**
     * Matches an enterprise edition whose gateway database settings name a usable database.
     */
    static final class GatewayDatabaseCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment environment = context.getEnvironment();
            EnterpriseEdition edition = EnterpriseEdition.resolve(
                    environment.getProperty(EnterpriseEdition.EDITION_PROPERTY), environment::getProperty);
            if (!edition.isEnterprise()) {
                return false;
            }
            return GatewayDbSettings.fromEnvironment(environment::getProperty).isUsable();
        }
    }
}
