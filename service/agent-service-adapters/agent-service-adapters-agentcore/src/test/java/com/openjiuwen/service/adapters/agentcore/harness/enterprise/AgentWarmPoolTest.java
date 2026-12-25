/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.AgentManager;
import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantAgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool.Lease;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentWarmPool.Status;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentWarmPool.Stats;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the behavior the Python {@code AgentWarmPool} has: the environment switch, the excluded
 * channels, the background preparation of a served slot, the pin that keeps a ready agent until the pool
 * notices it gave way, the pause while a request is served, and the limit on ready agents.
 */
class AgentWarmPoolTest {

    private static final Duration AWAIT = Duration.ofSeconds(5);

    private final List<String> disposed = new CopyOnWriteArrayList<>();

    @Test
    void theSwitchIsOnOnlyForAKnownOnValue() {
        assertThat(AgentWarmPool.enabledByEnv(name -> "1")).isTrue();
        assertThat(AgentWarmPool.enabledByEnv(name -> " TRUE ")).isTrue();
        assertThat(AgentWarmPool.enabledByEnv(name -> "Yes")).isTrue();
        assertThat(AgentWarmPool.enabledByEnv(name -> "on")).isTrue();
        assertThat(AgentWarmPool.enabledByEnv(name -> "0")).isFalse();
        assertThat(AgentWarmPool.enabledByEnv(name -> "off")).isFalse();
        assertThat(AgentWarmPool.enabledByEnv(name -> "")).isFalse();
        assertThat(AgentWarmPool.enabledByEnv(name -> null)).isFalse();
        assertThat(AgentWarmPool.enabledByEnv(name -> "maybe")).as("an unknown value is ignored").isFalse();
    }

    @Test
    void theEnterprisePoolIsWrappedOnlyWhenTheSwitchIsOn() {
        EnterpriseEdition enterprise = EnterpriseEdition.resolve("enterprise", name -> null);
        AgentPool off = AgentPool.of(enterprise, Set.of(), name -> "0");
        AgentPool on = AgentPool.of(enterprise, Set.of(), name -> "1");
        AgentPool personal = AgentPool.of(EnterpriseEdition.resolve("personal", name -> null), Set.of(),
                name -> "1");
        try {
            assertThat(off).isInstanceOf(TenantAgentPool.class);
            assertThat(on).isInstanceOf(AgentWarmPool.class);
            assertThat(personal).isSameAs(AgentPool.PER_REQUEST);
        } finally {
            off.close();
            on.close();
        }
    }

    @Test
    void anExcludedChannelIsServedWithoutAnyPreparation() {
        AgentWarmPool warm = warm(1);
        Lease<String> lease = warm.acquire(AgentWarmPool.WarmKey.of("t1", "a2a", "s1"), "v", () -> "agent",
                this::dispose);
        try {
            assertThat(warm.statusOf(lease)).isNull();
            warm.release(lease, this::dispose);
            assertThat(warm.stats()).isEqualTo(new Stats(0, 0, 0, 0, 0));
        } finally {
            warm.close();
        }
    }

    @Test
    void aServedSlotIsPreparedInTheBackgroundAndTheNextRequestTakesItReady() throws Exception {
        AgentWarmPool warm = warm(1);
        AtomicInteger builds = new AtomicInteger();
        Supplier<String> factory = () -> "agent-" + builds.incrementAndGet();
        try {
            Lease<String> first = warm.acquire("t1", "s1", "v", factory, this::dispose);
            assertThat(warm.statusOf(first)).isEqualTo(Status.WARMING);
            assertThat(warm.stats().ready()).as("nothing is prepared while a request is served").isZero();
            warm.release(first, this::dispose);

            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            assertThat(warm.stats()).isEqualTo(new Stats(1, 1, 0, 0, 0));

            Lease<String> second = warm.acquire("t1", "s1", "v", factory, this::dispose);
            assertThat(warm.statusOf(second)).isEqualTo(Status.READY);
            assertThat(second.agent()).isEqualTo("agent-1");
            assertThat(second.isPooled()).isTrue();
            warm.release(second, this::dispose);
            assertThat(builds).as("the ready agent is used again").hasValue(1);
        } finally {
            warm.close();
        }
        assertThat(disposed).containsExactly("agent-1");
    }

    @Test
    void aReadyAgentSurvivesGivingWayUntilThePoolNoticesAndIsThenRebuilt() throws Exception {
        TenantAgentPool tenants = tenants();
        AgentWarmPool warm = new AgentWarmPool(tenants, 1, 2, Duration.ofMillis(10));
        AtomicInteger builds = new AtomicInteger();
        Supplier<String> factory = () -> "agent-" + builds.incrementAndGet();
        try {
            warm.release(warm.acquire("t1", "s1", "v", factory, this::dispose), this::dispose);
            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            assertThat(warm.stats().ready()).isEqualTo(1);

            // A request of another variant gives the agent of the slot way, as a configuration change does.
            replaceSlotAgent(tenants, "s1");
            assertThat(disposed).as("the pin of the ready slot holds the agent").isEmpty();
            warm.release(warm.acquire("t1", "s2", "v", factory, this::dispose), this::dispose);

            assertThat(disposed).containsExactly("agent-1");
            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            AgentManager manager = tenants.peekAgentManager("t1");
            assertThat(manager.getAgentNowait("s1", "v")).isEqualTo("agent-3");
            assertThat(manager.getAgentNowait("s2", "v")).isEqualTo("agent-2");
            assertThat(warm.stats()).isEqualTo(new Stats(2, 2, 0, 0, 0));
        } finally {
            warm.close();
        }
    }

    @Test
    void aRequestWaitsForTheRunningPreparationAndPausesTheNext() throws Exception {
        TenantAgentPool tenants = tenants();
        AgentWarmPool warm = new AgentWarmPool(tenants, 1, 2, Duration.ofMillis(50));
        AtomicInteger builds = new AtomicInteger();
        AtomicBoolean slow = new AtomicBoolean(false);
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Supplier<String> factory = () -> {
            if (slow.get()) {
                building.countDown();
                await(finish);
            }
            return "agent-" + builds.incrementAndGet();
        };
        AtomicReference<Lease<String>> taken = new AtomicReference<>();
        CountDownLatch served = new CountDownLatch(1);
        Thread request = new Thread(() -> {
            taken.set(warm.acquire("t1", "s2", "v", factory, this::dispose));
            served.countDown();
        }, "warm-pool-request");
        try {
            warm.release(warm.acquire("t1", "s1", "v", factory, this::dispose), this::dispose);
            // The agent of the slot gave way to another variant, so the background preparation has to build one.
            replaceSlotAgent(tenants, "s1");
            slow.set(true);
            assertThat(building.await(5, TimeUnit.SECONDS)).isTrue();

            request.start();
            assertThat(served.await(200, TimeUnit.MILLISECONDS))
                    .as("a request waits for the preparation that is running").isFalse();
            finish.countDown();
            assertThat(served.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(warm.statusOf(taken.get())).isEqualTo(Status.WARMING);
            assertThat(warm.stats()).isEqualTo(new Stats(2, 1, 1, 0, 0));

            warm.release(taken.get(), this::dispose);
            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            assertThat(warm.stats()).isEqualTo(new Stats(2, 2, 0, 0, 0));
        } finally {
            finish.countDown();
            request.join(5000);
            warm.close();
        }
    }

    @Test
    void readyAgentsAreLimitedToTheConfiguredNumber() throws Exception {
        TenantAgentPool tenants = tenants();
        AgentWarmPool warm = new AgentWarmPool(tenants, 1, 1, Duration.ofMillis(50));
        AtomicInteger builds = new AtomicInteger();
        Supplier<String> factory = () -> "agent-" + builds.incrementAndGet();
        try {
            warm.release(warm.acquire("t1", "s1", "v", factory, this::dispose), this::dispose);
            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            warm.release(warm.acquire("t1", "s2", "v", factory, this::dispose), this::dispose);

            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            // The second slot waits in line for a free place; a key waiting for its preparation counts as warming.
            assertThat(warm.stats()).isEqualTo(new Stats(2, 1, 1, 0, 0));
        } finally {
            warm.close();
        }
    }

    @Test
    void aDeletedSessionIsNeverPreparedAgain() throws Exception {
        AgentWarmPool warm = new AgentWarmPool(tenants(), 1, 2, Duration.ofMillis(10));
        String slot = "default:agent:work:/tenants/t1/projects/session-1";
        try {
            warm.release(warm.acquire("t1", slot, "v", () -> "agent-1", this::dispose), this::dispose);
            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            assertThat(warm.stats().target()).isEqualTo(1);

            warm.cleanupSessionRuntime("session-1");

            assertThat(warm.stats().target()).isZero();
            assertThat(warm.stats().ready()).isZero();
            assertThat(warm.awaitIdle(AWAIT)).isTrue();
            assertThat(warm.stats()).isEqualTo(new Stats(0, 0, 0, 0, 0));
            assertThat(disposed).as("the agent stays with the tenant until the tenant goes idle").isEmpty();
        } finally {
            warm.close();
        }
    }

    private AgentWarmPool warm(int readySlots) {
        return new AgentWarmPool(tenants(), 1, readySlots, Duration.ofMillis(10));
    }

    private static TenantAgentPool tenants() {
        return new TenantAgentPool(10, null, Set.of(), Clock.systemUTC());
    }

    /**
     * Lends the agent of the slot to a request of another variant and takes it back, so the agent the pool
     * keeps for the recipe gives way without being released while the warm pool still pins it.
     */
    private static void replaceSlotAgent(TenantAgentPool tenants, String slot) {
        AgentPool.Lease<String> other = tenants.acquire("t1", slot, "another-variant", () -> "agent-other",
                agent -> {
                });
        tenants.release(other, agent -> {
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while building", interrupted);
        }
    }

    private void dispose(String agent) {
        disposed.add(agent);
    }
}
