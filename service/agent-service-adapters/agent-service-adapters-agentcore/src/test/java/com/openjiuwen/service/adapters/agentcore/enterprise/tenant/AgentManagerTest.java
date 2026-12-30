/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies the per-tenant {@code AgentManager} that {@code TenantAgentPool} now keeps for each tenant: slot
 * reuse, the one-request rule, variant replacement and cleanup.
 */
class AgentManagerTest {

    private final List<String> disposed = new ArrayList<>();

    @Test
    void theManagerKeepsOneAgentPerSlotAndLendsItToEveryRequest() {
        AgentManager manager = new AgentManager("t1");

        AgentPool.Lease<String> first = manager.acquire("s1", "v", () -> "agent-s1", this::dispose);
        assertThat(first.isPooled()).isTrue();
        assertThat(first.tenantKey()).isEqualTo("t1");
        manager.release(first, this::dispose);

        AgentPool.Lease<String> reused = manager.acquire("s1", "v", () -> "agent-other", this::dispose);
        assertThat(reused.agent()).isEqualTo("agent-s1");

        // A second slot has its own agent; a concurrent request of a busy slot borrows the same agent.
        AgentPool.Lease<String> otherSlot = manager.acquire("s2", "v", () -> "agent-s2", this::dispose);
        assertThat(otherSlot.agent()).isEqualTo("agent-s2");
        assertThat(manager.agents()).isEqualTo(2);

        AgentPool.Lease<String> concurrent = manager.acquire("s1", "v", () -> "agent-temp", this::dispose);
        assertThat(concurrent.isPooled()).isTrue();
        assertThat(concurrent.agent()).isEqualTo("agent-s1");
        manager.release(concurrent, this::dispose);
        assertThat(disposed).isEmpty();

        manager.release(otherSlot, this::dispose);
        manager.release(reused, this::dispose);
    }

    @Test
    void aChangedVariantReplacesTheSlotAgentAndCleanupRefusesNewRequests() {
        AgentManager manager = new AgentManager("t1");
        manager.release(manager.acquire("s1", "model-a", () -> "agent-a", this::dispose), this::dispose);

        AgentPool.Lease<String> rebuilt = manager.acquire("s1", "model-b", () -> "agent-b", this::dispose);
        assertThat(rebuilt.agent()).isEqualTo("agent-b");
        assertThat(disposed).containsExactly("agent-a");
        assertThat(manager.hasActive()).isTrue();
        manager.release(rebuilt, this::dispose);
        assertThat(manager.hasActive()).isFalse();

        manager.cleanup();
        assertThat(disposed).containsExactly("agent-a", "agent-b");
        assertThat(manager.agents()).isZero();
        assertThatThrownBy(() -> manager.acquire("s1", "v", () -> "agent-c", this::dispose))
                .isInstanceOf(IllegalStateException.class);
    }

    private void dispose(String agent) {
        disposed.add(agent);
    }
}
