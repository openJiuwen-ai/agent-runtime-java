/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseLogging;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

import org.slf4j.LoggerFactory;

/**
 * Applies the gateway's logging configuration to this process when it starts (design 6.4; port of the
 * Python logging policy reload).
 *
 * <p>The management plane writes the level of the Agent process into the {@code logging_config} row of the
 * gateway database. At startup the process reads that row and applies its {@code harness} column to the root
 * logger, so the level the console set survives a Pod rebuild. A personal edition applies nothing, and a
 * failed read or an unknown level keeps the level the configuration already has.
 *
 * @since 2026-12-23
 */
public final class EnterpriseLoggingApplier {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(EnterpriseLoggingApplier.class);

    private final EnterpriseEdition edition;
    private final GatewayAccess gateway;

    /**
     * Creates the applier.
     *
     * @param edition the edition the process runs
     * @param gateway the gateway database access
     */
    public EnterpriseLoggingApplier(EnterpriseEdition edition, GatewayAccess gateway) {
        this.edition = edition;
        this.gateway = gateway;
    }

    /**
     * Reads the logging configuration and applies it; called once, when the context assembles.
     */
    public void applyNow() {
        if (!edition.isEnterprise()) {
            return;
        }
        try {
            String level = EnterpriseLogging.harnessLevel(gateway.findLoggingConfigs());
            ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(Level.toLevel(level));
            LOG.info("AgentServer log level applied from the gateway: {}", level);
        } catch (RuntimeException error) {
            LOG.warn("AgentServer keeps its configured log level: reading the gateway logging configuration "
                    + "failed: {}", error.getMessage());
        }
    }
}
