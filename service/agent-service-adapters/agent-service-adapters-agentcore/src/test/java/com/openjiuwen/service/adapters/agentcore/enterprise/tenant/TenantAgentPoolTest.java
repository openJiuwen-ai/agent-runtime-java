/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies the port of the Python {@code TenantAgentPool}: reuse per tenant and slot, the single-request
 * rule, the capacity and idle evictions, the pinned tenant and the environment limits.
 */
class TenantAgentPoolTest {
    private final List<String> disposed = new ArrayList<>();
    private final MutableClock clock = new MutableClock(0);

    @Test
    void aTenantReusesTheAgentOfItsSlot() {
        TenantAgentPool pool = pool(10, Duration.ofSeconds(600));
        AgentPool.Lease<String> first = pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose);

        assertThat(first.isPooled()).isTrue();
        pool.release(first, this::dispose);
        AgentPool.Lease<String> second = pool.acquire("t1", "s1", "v", () -> "agent-2", this::dispose);

        assertThat(second.isPooled()).isTrue();
        assertThat(second.agent()).isEqualTo("agent-1");
        assertThat(pool.agents("t1")).isEqualTo(1);
        assertThat(disposed).isEmpty();
    }

    @Test
    void aBusyAgentIsLentToAConcurrentRequestOfTheSameSlot() {
        TenantAgentPool pool = pool(10, Duration.ofSeconds(600));
        AgentPool.Lease<String> first = pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose);
        AgentPool.Lease<String> concurrent = pool.acquire("t1", "s1", "v", () -> "agent-2", this::dispose);

        // As in Python: the same agent serves concurrent requests of its slot.
        assertThat(concurrent.isPooled()).isTrue();
        assertThat(concurrent.agent()).isEqualTo("agent-1");
        pool.release(concurrent, this::dispose);
        assertThat(disposed).isEmpty();
        assertThat(pool.agents("t1")).isEqualTo(1);

        pool.release(first, this::dispose);
        assertThat(pool.acquire("t1", "s1", "v", () -> "agent-3", this::dispose).agent()).isEqualTo("agent-1");
    }

    @Test
    void aChangedVariantRebuildsTheAgentOfTheSlot() {
        TenantAgentPool pool = pool(10, Duration.ofSeconds(600));
        pool.release(pool.acquire("t1", "s1", "model-a", () -> "agent-1", this::dispose), this::dispose);

        AgentPool.Lease<String> rebuilt = pool.acquire("t1", "s1", "model-b", () -> "agent-2", this::dispose);

        assertThat(rebuilt.isPooled()).isTrue();
        assertThat(rebuilt.agent()).isEqualTo("agent-2");
        assertThat(disposed).containsExactly("agent-1");
        assertThat(pool.agents("t1")).isEqualTo(1);
    }

    @Test
    void aTenantIsEvictedAfterTheIdleTime() {
        TenantAgentPool pool = pool(10, Duration.ofSeconds(600));
        pool.release(pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose), this::dispose);
        clock.advance(Duration.ofSeconds(600));
        assertThat(pool.acquire("t2", "s1", "v", () -> "agent-2", this::dispose).isPooled()).isTrue();
        assertThat(disposed).isEmpty();

        clock.advance(Duration.ofSeconds(1));
        pool.acquire("t3", "s1", "v", () -> "agent-3", this::dispose);

        // t1 crossed the idle time; the lookup of t3 is what swept it. t2 was served a second ago.
        assertThat(disposed).containsExactly("agent-1");
        assertThat(pool.tenants()).isEqualTo(2);
    }

    @Test
    void atCapacityTheLeastRecentlyUsedTenantIsEvicted() {
        TenantAgentPool pool = pool(2, Duration.ofSeconds(600));
        pool.release(pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose), this::dispose);
        pool.release(pool.acquire("t2", "s1", "v", () -> "agent-2", this::dispose), this::dispose);
        // Serving t1 again makes t2 the least recently used tenant.
        clock.advance(Duration.ofSeconds(1));
        pool.release(pool.acquire("t1", "s1", "v", () -> "agent-x", this::dispose), this::dispose);

        assertThat(pool.acquire("t3", "s1", "v", () -> "agent-3", this::dispose).isPooled()).isTrue();

        assertThat(disposed).containsExactly("agent-2");
        assertThat(pool.tenants()).isEqualTo(2);
        assertThat(pool.agents("t1")).isEqualTo(1);
    }

    @Test
    void aServingTenantIsNotEvictedAndTheNewcomerIsNotKept() {
        TenantAgentPool pool = pool(1, Duration.ofSeconds(600));
        AgentPool.Lease<String> serving = pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose);
        AgentPool.Lease<String> newcomer = pool.acquire("t2", "s1", "v", () -> "agent-2", this::dispose);

        // Every place is taken by a tenant that cannot go: the newcomer gets an agent of its own.
        assertThat(newcomer.isPooled()).isFalse();
        assertThat(disposed).isEmpty();
        pool.release(newcomer, this::dispose);
        assertThat(disposed).containsExactly("agent-2");
        pool.release(serving, this::dispose);
        assertThat(pool.acquire("t1", "s1", "v", () -> "agent-x", this::dispose).agent()).isEqualTo("agent-1");
    }

    @Test
    void aPinnedTenantNeverExpiresAndTakesNoCapacity() {
        TenantAgentPool pool = new TenantAgentPool(1, Duration.ofSeconds(600), Set.of("default"), clock);
        pool.release(pool.acquire("default", "s1", "v", () -> "agent-default", this::dispose), this::dispose);

        AgentPool.Lease<String> first = pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose);
        assertThat(first.isPooled()).isTrue();
        pool.release(first, this::dispose);
        clock.advance(Duration.ofSeconds(3600));
        assertThat(pool.acquire("t2", "s1", "v", () -> "agent-2", this::dispose).isPooled()).isTrue();

        // t1 expired and t2 was admitted; the pinned tenant is still there.
        assertThat(disposed).containsExactly("agent-1");
        assertThat(pool.agents("default")).isEqualTo(1);
    }

    @Test
    void withoutLimitsNothingIsEvicted() {
        TenantAgentPool pool = new TenantAgentPool(null, null, Set.of(), clock);
        for (int index = 0; index < 150; index++) {
            String tenant = "t" + index;
            pool.release(pool.acquire(tenant, "s1", "v", () -> "agent-" + tenant, this::dispose), this::dispose);
        }
        clock.advance(Duration.ofDays(1));
        pool.acquire("t-new", "s1", "v", () -> "agent-new", this::dispose);

        assertThat(disposed).isEmpty();
        assertThat(pool.tenants()).isEqualTo(151);
    }

    @Test
    void closeReleasesEveryAgentOnce() {
        TenantAgentPool pool = pool(10, Duration.ofSeconds(600));
        AgentPool.Lease<String> serving = pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose);
        pool.release(pool.acquire("t1", "s2", "v", () -> "agent-2", this::dispose), this::dispose);

        pool.close();
        pool.close();
        // The request that was still serving finds its agent gone and has nothing left to hand back.
        pool.release(serving, this::dispose);

        assertThat(disposed).containsExactlyInAnyOrder("agent-1", "agent-2");
        assertThat(pool.tenants()).isZero();
        assertThatThrownBy(() -> pool.acquire("t1", "s1", "v", () -> "agent", this::dispose))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrentFirstRequestsOfATenantCreateOneAgent() throws Exception {
        TenantAgentPool pool = pool(10, Duration.ofSeconds(600));
        AtomicInteger creations = new AtomicInteger();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(8, 8, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> new Thread(runnable, "pool-test"));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AgentPool.Lease<String>>> leases = new ArrayList<>();
        try {
            for (int index = 0; index < 8; index++) {
                leases.add(executor.submit(() -> {
                    start.await();
                    return pool.acquire("t1", "s1", "v", () -> "agent-" + creations.incrementAndGet(),
                            this::dispose);
                }));
            }
            start.countDown();
            int pooled = 0;
            for (Future<AgentPool.Lease<String>> lease : leases) {
                if (lease.get(10, TimeUnit.SECONDS).isPooled()) {
                    pooled++;
                }
            }
            for (Future<AgentPool.Lease<String>> lease : leases) {
                pool.release(lease.get(10, TimeUnit.SECONDS), this::dispose);
            }

            assertThat(pooled).as("every request borrows the one agent").isEqualTo(8);
            assertThat(creations).hasValue(1);
            assertThat(pool.agents("t1")).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
        // Every request borrowed the one agent that was built.
        assertThat(creations).hasValue(1);
        assertThat(disposed).isEmpty();
    }

    @Test
    void eachTenantIsServedByItsOwnAgentManagerAndEvictionClosesIt() {
        TenantAgentPool pool = pool(1, Duration.ofSeconds(600));
        pool.release(pool.acquire("t1", "s1", "v", () -> "agent-t1", this::dispose), this::dispose);

        AgentManager t1 = pool.peekAgentManager("t1");
        assertThat(t1.tenantKey()).isEqualTo("t1");
        assertThat(pool.peekAgentManager("t1")).isSameAs(t1);
        assertThat(pool.managers()).containsExactly(t1);
        assertThat(t1.agents()).isEqualTo(1);

        // The newcomer evicts t1's manager, which releases its agents and refuses later requests.
        pool.release(pool.acquire("t2", "s1", "v", () -> "agent-t2", this::dispose), this::dispose);
        assertThat(pool.peekAgentManager("t2")).isNotSameAs(t1);
        assertThat(disposed).containsExactly("agent-t1");
        assertThatThrownBy(() -> t1.acquire("s1", "v", () -> "agent-x", this::dispose))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void limitsComeFromTheEnvironmentLikeThePythonOnes() {
        assertThat(poolOf("5", "30").acquire("t1", "s1", "v", () -> "a", this::dispose).isPooled()).isTrue();

        // Blank and non-positive values remove a limit; an invalid value keeps the default.
        TenantAgentPool unlimited = poolOf("", "0");
        for (int index = 0; index < 3; index++) {
            String tenant = "t" + index;
            assertThat(unlimited.acquire(tenant, "s1", "v", () -> "agent-" + tenant, this::dispose).isPooled())
                    .isTrue();
        }
        assertThat(unlimited.tenants()).isEqualTo(3);

        TenantAgentPool invalid = poolOf("not-a-number", "soon");
        invalid.release(invalid.acquire("t1", "s1", "v", () -> "agent-1", this::dispose), this::dispose);
        assertThat(invalid.tenants()).isEqualTo(1);
    }

    @Test
    void theCapacityOfTheEnvironmentIsHonoured() {
        TenantAgentPool pool = poolOf("1", "600");
        pool.release(pool.acquire("t1", "s1", "v", () -> "agent-1", this::dispose), this::dispose);

        assertThat(pool.acquire("t2", "s1", "v", () -> "agent-2", this::dispose).isPooled()).isTrue();

        assertThat(disposed).containsExactly("agent-1");
    }

    private TenantAgentPool pool(int maxSize, Duration ttl) {
        return new TenantAgentPool(maxSize, ttl, Set.of(), clock);
    }

    private TenantAgentPool poolOf(String maxSize, String ttl) {
        return TenantAgentPool.fromEnvironment(
                name -> switch (name) {
                    case TenantAgentPool.MAX_SIZE_ENVIRONMENT -> maxSize;
                    case TenantAgentPool.TTL_ENVIRONMENT -> ttl;
                    default -> null;
                }, Set.of());
    }

    private void dispose(String agent) {
        disposed.add(agent);
    }

    static final class MutableClock extends Clock {
        private long millis;

        MutableClock(long startMillis) {
            millis = startMillis;
        }

        void advance(Duration duration) {
            millis += duration.toMillis();
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            return java.time.Instant.ofEpochMilli(millis);
        }
    }
}
