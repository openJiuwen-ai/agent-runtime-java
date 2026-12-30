/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies that an enterprise edition reads its workspace quota policies when the process starts, and
 * that a personal edition does not read them at all.
 */
class EnterpriseQuotaPolicyLoaderTest {
    /** Environment switch that turns the workspace quota on. */
    private static final String QUOTA_ENABLED = "WORKSPACE_QUOTA_ENABLED";

    @TempDir
    Path temp;

    @Test
    void anEnterpriseEditionReadsThePoliciesAtStartUp() {
        AtomicInteger reads = new AtomicInteger();
        EnterpriseWorkspace workspace = workspace("enterprise", reads);

        new EnterpriseQuotaPolicyLoader(EnterpriseEdition.resolve("enterprise", name -> null), workspace)
                .applyNow();

        assertThat(reads).hasValue(1);
        // The policies read at start-up are younger than two seconds: the first request does not read again.
        workspace.quota().reloadPolicies(false);
        assertThat(reads).hasValue(1);
    }

    @Test
    void aPersonalEditionReadsNothing() {
        AtomicInteger reads = new AtomicInteger();

        new EnterpriseQuotaPolicyLoader(EnterpriseEdition.resolve("personal", name -> null),
                workspace("personal", reads)).applyNow();

        assertThat(reads).hasValue(0);
    }

    private EnterpriseWorkspace workspace(String edition, AtomicInteger reads) {
        GatewayAccess gateway = new CountingGateway(reads);
        return new EnterpriseWorkspace(temp, EnterpriseEdition.resolve(edition, name -> null), gateway,
                name -> QUOTA_ENABLED.equals(name) ? "1" : null);
    }

    /** A gateway access that counts how often the quota policies are read and answers nothing else. */
    private record CountingGateway(AtomicInteger reads) implements GatewayAccess {
        @Override
        public List<Map<String, Object>> findWorkspaceQuotaPolicies() {
            reads.incrementAndGet();
            return List.of(Map.of("policy_id", "default"));
        }

        @Override
        public List<Map<String, Object>> findLoggingConfigs() {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> findUserPreference(String userId) {
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId,
                String botId) {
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
