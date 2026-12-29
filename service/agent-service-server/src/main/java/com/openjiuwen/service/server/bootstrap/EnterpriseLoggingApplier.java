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

import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Applies the harness log level the gateway database carries, when the process starts.
 *
 * <p>Python reads the {@code logging_config} row once, when a pod starts, and applies the level of the
 * {@code harness} column to its own process. A changed level reaches a pod through its rebuild, not through a
 * reload, so this applier reads the row once as well.</p>
 *
 * <p>A row without a valid {@code harness} level, and a read that fails, leave the level the process is
 * configured with.</p>
 *
 * @since 2026-12-25
 */
public final class EnterpriseLoggingApplier {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(EnterpriseLoggingApplier.class);

    private final EnterpriseEdition edition;
    private final GatewayAccess gateway;

    /**
     * Creates an applier that reads the level once, when the context assembles.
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
        apply();
    }

    private boolean apply() {
        if (!edition.isEnterprise()) {
            return false;
        }
        FutureTask<Boolean> read = new FutureTask<>(this::applyFromGateway);
        read.run();
        try {
            return Boolean.TRUE.equals(read.get());
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            LOG.warn("AgentServer keeps its log level: reading the gateway logging configuration failed: {}",
                    cause.getMessage());
            return false;
        } catch (InterruptedException interrupted) {
            LOG.warn("AgentServer keeps its log level: reading the gateway logging configuration failed: {}",
                    interrupted.getMessage());
            return false;
        }
    }

    private boolean applyFromGateway() {
        Optional<String> level = EnterpriseLogging.explicitHarnessLevel(gateway.findLoggingConfigs());
        if (level.isEmpty()) {
            // No row names a level: the configured level stays, as an empty column does in Python.
            LOG.debug("AgentServer keeps its configured log level: the gateway names none");
            return false;
        }
        Object logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        if (!(logger instanceof Logger root)) {
            throw new IllegalStateException("Root logger is not a Logback logger");
        }
        Level target = Level.toLevel(level.get());
        if (root.getLevel() != target) {
            root.setLevel(target);
            LOG.info("AgentServer log level applied from the gateway: {}", target);
        }
        return true;
    }
}
