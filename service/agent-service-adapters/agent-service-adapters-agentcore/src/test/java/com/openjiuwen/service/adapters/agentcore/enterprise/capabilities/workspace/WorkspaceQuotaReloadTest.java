/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the policy reload of the workspace quota: a forced read bypasses the two-second cache, and a
 * read that fails keeps the policies read before.
 */
class WorkspaceQuotaReloadTest {

    private static final Map<String, Object> POLICY = Map.of("policy_id", "default", "limit_bytes", 10L);

    @Test
    void aForcedReadBypassesTheCacheAndAnUnforcedOneDoesNot() {
        AtomicInteger reads = new AtomicInteger();
        WorkspaceQuota quota = quota(() -> {
            reads.incrementAndGet();
            return List.of(POLICY);
        });

        assertThat(quota.reloadPolicies(true)).hasSize(1);
        assertThat(quota.reloadPolicies(true)).hasSize(1);
        assertThat(reads).hasValue(2);

        quota.reloadPolicies(false);
        assertThat(reads).as("the policies read before are younger than two seconds").hasValue(2);
    }

    @Test
    void aFailedReadKeepsThePoliciesReadBefore() {
        AtomicBoolean failing = new AtomicBoolean();
        WorkspaceQuota quota = quota(() -> {
            if (failing.get()) {
                throw new IllegalStateException("gateway unavailable");
            }
            return List.of(POLICY);
        });
        assertThat(quota.reloadPolicies(true)).hasSize(1);

        failing.set(true);

        assertThat(quota.reloadPolicies(true)).hasSize(1);
    }

    @Test
    void aQuotaThatIsOffReadsNothing() {
        AtomicInteger reads = new AtomicInteger();
        WorkspaceQuota quota = new WorkspaceQuota(false, () -> {
            reads.incrementAndGet();
            return List.of(POLICY);
        }, name -> "1");

        assertThat(quota.reloadPolicies(true)).isEmpty();
        assertThat(reads).hasValue(0);
    }

    private static WorkspaceQuota quota(java.util.function.Supplier<List<Map<String, Object>>> policies) {
        return new WorkspaceQuota(true, policies, name -> WorkspaceQuota.FEATURE_ENABLED_ENVIRONMENT.equals(name)
                ? "1" : null);
    }
}
