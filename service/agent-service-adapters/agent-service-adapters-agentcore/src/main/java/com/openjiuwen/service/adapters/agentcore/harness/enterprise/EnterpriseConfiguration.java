/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.EffectiveConfigLoader;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.EnterpriseConfigResolver;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayConnectionPool;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayDbSettings;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayStore;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.JdbcGatewayStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Assembles the enterprise capabilities of the AgentServer.
 *
 * <p>The configuration registers the edition switch only; the enterprise beans are added here as the migration
 * proceeds. A personal edition resolves to an {@link EnterpriseEdition} whose {@code isEnterprise()} answers
 * false, and nothing else is created: no enterprise implementation class is instantiated, and the behaviour of
 * the personal edition does not change (design D3).
 *
 * <p>An enterprise edition whose assembly fails must not fall back to the personal edition: a configuration
 * that cannot provide a required enterprise bean fails the startup, the way Python refuses to assemble a
 * broken enterprise plane.
 *
 * @since 2026-12-22
 */
@AutoConfiguration
public class EnterpriseConfiguration {
    private static final Logger log = LoggerFactory.getLogger(EnterpriseConfiguration.class);

    /**
     * Creates the configuration.
     */
    public EnterpriseConfiguration() {
    }

    /**
     * Resolves the edition from the Spring property and, when it is absent, from the deployment environment.
     *
     * @param environment the environment the property is read from
     * @return the edition
     */
    @Bean
    @ConditionalOnMissingBean(EnterpriseEdition.class)
    public EnterpriseEdition enterpriseEdition(Environment environment) {
        EnterpriseEdition edition = EnterpriseEdition.resolve(
                environment.getProperty(EnterpriseEdition.EDITION_PROPERTY),
                System::getenv);
        log.info("AgentServer edition resolved: {}", edition.isEnterprise() ? "enterprise" : "personal");
        return edition;
    }

    /**
     * Opens the gateway database for the capabilities that read more than templates: the workspace quota
     * policies, the logging configuration and the stored usage.
     *
     * <p>A personal edition gets {@link GatewayAccess#NONE}: nothing is read and nothing is written. An
     * enterprise edition reads the connection settings from the deployment environment and fails the startup
     * when they are unusable — an enterprise instance without its gateway database must not come up
     * half-configured (design D1, D3).
     *
     * @param edition the resolved edition
     * @return the access, which is also the store the configuration source reads through
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(GatewayAccess.class)
    public GatewayAccess gatewayAccess(EnterpriseEdition edition) {
        if (!edition.isEnterprise()) {
            log.info("AgentServer edition is personal: the gateway database stays closed");
            return GatewayAccess.NONE;
        }
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(System::getenv);
        if (!settings.isUsable()) {
            throw new IllegalStateException("enterprise edition requires a usable gateway database configuration, "
                    + "got: " + settings);
        }
        log.info("AgentServer gateway database opened: {}", settings);
        GatewayConnectionPool pool = new GatewayConnectionPool(settings);
        return settings.isSqlite() ? JdbcGatewayStore.sqlite(pool) : new JdbcGatewayStore(pool);
    }

    /**
     * Assembles the enterprise configuration source over the gateway database the access opened.
     *
     * <p>A personal edition answers {@link EnterpriseAgentOptions#EMPTY}: the local configuration applies
     * unchanged.
     *
     * @param edition the resolved edition
     * @param access the gateway database access
     * @return the configuration source
     */
    @Bean
    @ConditionalOnMissingBean(EnterpriseAgentOptions.class)
    public EnterpriseAgentOptions enterpriseAgentOptions(EnterpriseEdition edition, GatewayAccess access) {
        if (!edition.isEnterprise()) {
            return EnterpriseAgentOptions.EMPTY;
        }
        if (!(access instanceof GatewayStore store)) {
            throw new IllegalStateException("the enterprise configuration source needs a gateway store, "
                    + "got: " + access.getClass().getName());
        }
        return new EnterpriseConfigResolver(new EffectiveConfigLoader(store));
    }
}
