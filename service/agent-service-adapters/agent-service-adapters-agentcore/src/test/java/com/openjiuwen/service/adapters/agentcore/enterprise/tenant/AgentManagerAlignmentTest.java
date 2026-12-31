/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies the manager and pool behavior the Python {@code AgentManager} has beyond lending agents: pins,
 * the deferred release of a replaced agent, session runtime cleanup, and a close that keeps the agents it
 * failed to release.
 */
class AgentManagerAlignmentTest {

    private final List<String> disposed = new ArrayList<>();

    @Test
    void aReplacedAgentStaysUntilItsLastBorrowerAndPinAreGone() {
        AgentManager manager = new AgentManager("t1");
        AgentPool.Lease<String> first = manager.acquire("s1", "v1", () -> "agent-v1", this::dispose);
        manager.pin("agent-v1");

        AgentPool.Lease<String> second = manager.acquire("s1", "v2", () -> "agent-v2", this::dispose);

        assertThat(second.agent()).isEqualTo("agent-v2");
        assertThat(manager.getAgentNowait("s1", "v1")).as("the slot now holds the new agent").isNull();
        assertThat(manager.getAgentNowait("s1", "v2")).isEqualTo("agent-v2");
        manager.release(first, this::dispose);
        assertThat(disposed).as("still pinned").isEmpty();

        manager.unpin("agent-v1");

        assertThat(disposed).containsExactly("agent-v1");
        assertThat(manager.agents()).isEqualTo(1);
    }

    @Test
    void aReplacedAgentNobodyHoldsIsReleasedAtOnce() {
        AgentManager manager = new AgentManager("t1");
        manager.release(manager.acquire("s1", "v1", () -> "agent-v1", this::dispose), this::dispose);

        manager.acquire("s1", "v2", () -> "agent-v2", this::dispose);

        assertThat(disposed).containsExactly("agent-v1");
    }

    @Test
    void theSessionRuntimeIsClearedInEveryAgentThatHandlesSessions() {
        AgentManager manager = new AgentManager("t1");
        RecordingHandler aware = new RecordingHandler(true);
        RecordingHandler silent = new RecordingHandler(false);
        park(manager, "s1", aware);
        park(manager, "s2", silent);

        assertThat(manager.cleanupSessionRuntime("session-1")).isTrue();
        assertThat(aware.cleared).containsExactly("session-1");
        assertThat(silent.cleared).isEmpty();
        assertThat(manager.cleanupSessionRuntime(" ")).isFalse();
    }

    @Test
    void aFailedSessionCleanupIsReportedAfterEveryAgentWasAsked() {
        AgentManager manager = new AgentManager("t1");
        RecordingHandler failing = new RecordingHandler(true);
        RecordingHandler working = new RecordingHandler(true);
        failing.fail = true;
        park(manager, "s1", failing);
        park(manager, "s2", working);

        assertThatThrownBy(() -> manager.cleanupSessionRuntime("session-1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("session-1");
        assertThat(working.cleared).containsExactly("session-1");
    }

    @Test
    void aCloseKeepsTheAgentsItFailedToReleaseAndReachesThemAgain() {
        AgentManager manager = new AgentManager("t1");
        AtomicInteger failures = new AtomicInteger(1);
        AgentPool.Disposer<String> flaky = agent -> {
            if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("still running");
            }
            disposed.add(agent);
        };
        manager.release(manager.acquire("s1", "v", () -> "agent-s1", flaky), this::dispose);
        manager.release(manager.acquire("s2", "v", () -> "agent-s2", this::dispose), this::dispose);

        assertThatThrownBy(manager::cleanup).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("1 agent(s)");
        assertThat(disposed).containsExactly("agent-s2");
        assertThatThrownBy(() -> manager.acquire("s1", "v", () -> "agent-x", this::dispose))
                .isInstanceOf(IllegalStateException.class);

        manager.cleanup();

        assertThat(disposed).containsExactlyInAnyOrder("agent-s1", "agent-s2");
    }

    @Test
    void thePoolAnswersWithoutCreatingAndClearsTheSessionRuntime() {
        TenantAgentPool pool = new TenantAgentPool(10, Duration.ofSeconds(600), Set.of(), Clock.systemUTC());
        assertThat(pool.peekAgentManager("t1")).isNull();

        park(pool, "t1", "s1", new RecordingHandler(false));
        AgentManager manager = pool.peekAgentManager("t1");

        assertThat(manager).isNotNull();
        assertThat(pool.touchManagerIfSame("t1", manager)).isTrue();
        assertThat(pool.touchManagerIfSame("t1", new AgentManager("t1"))).isFalse();
        assertThat(pool.cleanupSessionRuntime("session-1")).as("no agent handles sessions").isFalse();

        AgentPool perRequest = AgentPool.PER_REQUEST;
        assertThat(perRequest.cleanupSessionRuntime("session-1")).isFalse();
    }

    /** An agent that records the session operations the manager asks for. */
    private static final class RecordingHandler implements AgentHandler {
        private final List<String> cleared = new ArrayList<>();
        private final boolean sessionOperations;
        private boolean fail;

        private RecordingHandler(boolean sessionOperations) {
            this.sessionOperations = sessionOperations;
        }

        @Override
        public com.openjiuwen.service.spec.dto.QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        }

        @Override
        public void clearSession(String conversationId) {
            if (fail) {
                throw new IllegalStateException("adapter busy");
            }
            cleared.add(conversationId);
        }

        @Override
        public boolean supportsSessionOperations() {
            return sessionOperations;
        }
    }

    /** Lends an agent once and gives it back, so that the manager keeps it for the slot. */
    private static <T> void park(AgentManager manager, String slot, T agent) {
        AgentPool.Lease<T> lease = manager.acquire(slot, "v", () -> agent, held -> {
        });
        manager.release(lease, held -> {
        });
    }

    /** Lends an agent of a pool once and gives it back. */
    private static <T> void park(AgentPool pool, String tenant, String slot, T agent) {
        AgentPool.Lease<T> lease = pool.acquire(tenant, slot, "v", () -> agent, held -> {
        });
        pool.release(lease, held -> {
        });
    }

    private void dispose(String agent) {
        disposed.add(agent);
    }
}
