/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Verifies that the harness log level follows the gateway configuration when the process starts, as the
 * Python pod reads it once at start-up, and that nothing else moves it.
 */
class EnterpriseLoggingApplierTest {
    private static final Logger ROOT = rootLogger();

    private Level original;

    /**
     * Resolves the root logger as its Logback implementation.
     *
     * @return the root logger
     */
    private static Logger rootLogger() {
        org.slf4j.Logger logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        if (logger instanceof Logger logbackLogger) {
            return logbackLogger;
        }
        throw new IllegalStateException("Root logger is not a Logback logger");
    }

    @BeforeEach
    void remember() {
        original = ROOT.getLevel();
    }

    @AfterEach
    void restore() {
        ROOT.setLevel(original);
    }

    @Test
    void aHarnessLevelIsAppliedAtStartUp() {
        EnterpriseLoggingApplier applier = new EnterpriseLoggingApplier(enterprise(),
                gateway(() -> List.of(Map.of("harness", "WARNING"))));

        applier.applyNow();

        assertThat(ROOT.getLevel()).isEqualTo(Level.WARN);
    }

    @Test
    void aRowWithoutALevelLeavesTheConfiguredLevel() {
        ROOT.setLevel(Level.ERROR);
        EnterpriseLoggingApplier applier = new EnterpriseLoggingApplier(enterprise(),
                gateway(() -> List.of(Map.of("harness", "  "))));

        applier.applyNow();

        assertThat(ROOT.getLevel()).isEqualTo(Level.ERROR);
    }

    @Test
    void aFailedReadKeepsTheLevel() {
        EnterpriseLoggingApplier applier = new EnterpriseLoggingApplier(enterprise(), gateway(() -> {
            throw new IllegalStateException("gateway unavailable");
        }));

        applier.applyNow();

        assertThat(ROOT.getLevel()).isEqualTo(original);
    }

    @Test
    void aPersonalEditionNeverTouchesTheLevel() {
        ROOT.setLevel(Level.TRACE);
        EnterpriseLoggingApplier applier = new EnterpriseLoggingApplier(
                EnterpriseEdition.resolve("personal", name -> null),
                gateway(() -> List.of(Map.of("harness", "ERROR"))));

        applier.applyNow();

        assertThat(ROOT.getLevel()).isEqualTo(Level.TRACE);
    }

    private static EnterpriseEdition enterprise() {
        return EnterpriseEdition.resolve("enterprise", name -> null);
    }

    private static GatewayAccess gateway(Supplier<List<Map<String, Object>>> rows) {
        return new RowsGateway(rows);
    }

    /** A gateway access that answers the logging configuration rows it is given and nothing else. */
    private record RowsGateway(Supplier<List<Map<String, Object>>> rows) implements GatewayAccess {
        @Override
        public List<Map<String, Object>> findLoggingConfigs() {
            return rows.get();
        }

        @Override
        public List<Map<String, Object>> findWorkspaceQuotaPolicies() {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> findUserPreference(String userId) {
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId, String botId) {
            return Optional.empty();
        }

        @Override
        public void insertWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                LocalDateTime reportedAt) {
        }

        @Override
        public void updateWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                LocalDateTime reportedAt) {
        }

        @Override
        public void close() {
        }
    }
}
