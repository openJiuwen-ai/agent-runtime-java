/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of agent_runtime/tests/resource_manager/test_resilience.py.
 *
 * <p>RM resilience: abnormal lifecycle paths (defect 5 regression net). Real environment lesson of 2026-08-26:
 * when a graceful shutdown cancelled an in-flight autoscale deploy tick, the deploying placeholder was not
 * cleared -> the leaked placeholder counted against max_pods and blocked the pool forever. The red line "error
 * paths must clear the placeholder" must cover the cancellation path. Java cancellation = thread interrupt.
 *
 * @since 2026-12-18
 */
class ResilienceTest {

    private static final String SCOPE = "scope-resilience";

    private RmRuntime.RedisFixture redisFixture;

    private ResourceState rmState;

    private FakeK8sPodClient k8s;

    @BeforeEach
    void setUp() {
        redisFixture = RmRuntime.RedisFixture.start();
        rmState = redisFixture.rmState();
        k8s = new FakeK8sPodClient();
    }

    @AfterEach
    void tearDown() {
        redisFixture.close();
    }

    /** Python fixture {@code nat_cfg}: a valid pod_spec (autoscale warm-up needs a non-empty pod_spec_json). */
    private static Map<String, Object> natCfg() {
        Map<String, Object> main = new LinkedHashMap<>();
        main.put("name", "agent");
        main.put("image", "agentserver:1.0");
        main.put("ports", List.of(Map.of("name", "sse", "container_port", 8080)));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("main_container", main);
        spec.put("namespace", "default");
        spec.put("sse_path", "/sse");
        return spec;
    }

    private static void saveConfig(ResourceState state, String scopeId) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("min_idle_pods", 1);
        cfg.put("max_pods", 2);
        cfg.put("pod_ttl", 300);
        cfg.put("deploy_ver", "ver1");
        cfg.put("pod_spec_json", JsonColumnCodec.dumps(natCfg()));
        state.saveScopeConfig(scopeId, cfg);
    }

    private static long nowTs() {
        return Instant.now().getEpochSecond();
    }

    private ResourceSweeper sweeper(ResourceState state, K8sPodClient client, SessionManagerFacade sm,
        ResourceOrchestrator orchestrator) {
        return new ResourceSweeper(state, client, sm, orchestrator, ResourceSweeper.HEALTH_FAIL_THRESHOLD, null,
            "full", Clock.systemUTC());
    }

    /** Python {@code _SlowK8s}: deploy is delayed artificially (creates the cancellation window). */
    static final class SlowK8s extends FakeK8sPodClient {
        final CountDownLatch inDeploy = new CountDownLatch(1);

        volatile long deployDelayMs;

        SlowK8s(long deployDelayMs) {
            this.deployDelayMs = deployDelayMs;
        }

        @Override
        public PodDeployInfo deploy(Map<String, Object> podSpec) {
            inDeploy.countDown();
            try {
                Thread.sleep(deployDelayMs); // cancellation window
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                CancellationException cancelled = new CancellationException("deploy cancelled");
                cancelled.initCause(exc);
                throw cancelled;
            }
            return super.deploy(podSpec);
        }
    }

    /** Runs a tick on its own thread and cancels it (Python {@code task.cancel()}) once deploy is entered. */
    private static Throwable runAndCancel(Runnable tick, SlowK8s slow) throws InterruptedException {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                tick.run();
            } catch (RuntimeException exc) {
                thrown.set(exc);
            }
        }, "resilience-tick");
        worker.start();
        assertThat(slow.inDeploy.await(2, TimeUnit.SECONDS)).isTrue(); // inside deploy
        worker.interrupt(); // simulated shutdown cancellation
        worker.join(5_000);
        assertThat(worker.isAlive()).isFalse();
        return thrown.get();
    }

    @Test
    void autoscaleOnce_cancelledMidDeploy_clearsPlaceholderAndLocks() throws InterruptedException {
        // Given a slow deploy (graceful shutdown semantics)
        SlowK8s slow = new SlowK8s(5_000);
        ResourceSweeper sweeper = sweeper(rmState, slow, null, new ResourceOrchestrator(rmState, slow));
        saveConfig(rmState, SCOPE);

        // When the tick is cancelled inside deploy
        Throwable thrown = runAndCancel(sweeper::autoscaleOnce, slow);

        // Then the cancellation propagates and the placeholder (red line), the pool and the lock are clean
        assertThat(thrown).isInstanceOf(CancellationException.class);
        assertThat(rmState.deployingCount(SCOPE)).as("cancel path leaked the deploying placeholder").isZero();
        assertThat(rmState.idlePods(SCOPE)).isEmpty();
        assertThat(rmState.redis.hasKey(rmState.k.lockDeploy(SCOPE))).isFalse();
    }

    @Test
    void autoscaleOnce_afterCancel_nextTickSucceeds() throws InterruptedException {
        // Given a first tick cancelled mid-deploy
        SlowK8s slow = new SlowK8s(5_000);
        ResourceOrchestrator orchestrator = new ResourceOrchestrator(rmState, slow);
        ResourceSweeper sweeper = sweeper(rmState, slow, null, orchestrator);
        saveConfig(rmState, SCOPE);
        assertThat(runAndCancel(sweeper::autoscaleOnce, slow)).isInstanceOf(CancellationException.class);

        // When the second tick deploys at once
        slow.deployDelayMs = 0;
        sweeper.autoscaleOnce();

        // Then the pool self-heals: the warm Pod is in, no leaked placeholder blocks max_pods
        assertThat(rmState.idlePods(SCOPE)).hasSize(1);
        assertThat(rmState.deployingCount(SCOPE)).isZero();
        assertThat(rmState.podCount(SCOPE)).isEqualTo(1);
    }

    @Test
    void deployAndRegister_registerFails_deletesOrphanPod() {
        // Given REGISTER failing with an exception that carries no pod_id (simulated Redis outage)
        ResourceState failing = new ResourceState(redisFixture.redis, new RMKeys(RmRuntime.RM_PREFIX), null) {
            @Override
            public void registerPod(String podId, String scopeId, String podSseUrl, String podIp,
                String namespace, String deployVer, String deployToken, boolean idleFlag, long now,
                Integer ssePort, String healthPath, boolean external) {
                throw new IllegalStateException("simulated redis outage during REGISTER");
            }
        };
        ResourceOrchestrator orchestrator = new ResourceOrchestrator(failing, k8s);

        // When / Then the error maps to DeployFailed
        assertThatThrownBy(() -> orchestrator.deployAndRegister(SCOPE, natCfg(), "ver1", "tok-1", true))
            .isInstanceOf(DeployFailed.class);
        // And the physical Pod is deleted through the info at hand (no orphan outside pods:all)
        assertThat(k8s.deleted).as("register failure did not delete the physical Pod").hasSize(1);
        assertThat(k8s.pods).as("no orphan Pod may remain in the fake cluster").isEmpty();
    }

    @Test
    void purgeAndNotify_k8sDeleteFails_skipsPurgeThenRetries() {
        // Given a registered Pod and a delete that fails once (non-404)
        SessionManagerFacade spy = mock(SessionManagerFacade.class);
        ResourceSweeper sweeper = sweeper(rmState, k8s, spy, null);
        rmState.registerPod("pod-purge-1", SCOPE, "http://10.42.0.9:8080/sse", "10.42.0.9", "default", "ver1",
            "tok-purge", true, nowTs(), 8080, "/health", false);
        k8s.setDeleteFailures(1);

        // When the first attempt runs
        sweeper.purgeAndNotify("pod-purge-1");

        // Then nothing is purged (a live Pod must not leave the Redis enumeration source)
        assertThat(rmState.podIds(SCOPE)).containsExactly("pod-purge-1");
        assertThat(rmState.podInfo("pod-purge-1")).isNotEmpty();
        verify(spy, never()).notifyPodDead(anyString());
        assertThat(k8s.deleted).isEmpty();

        // When the next tick retries
        sweeper.purgeAndNotify("pod-purge-1");

        // Then the record is cleared and the SM notified exactly once
        assertThat(rmState.podIds(SCOPE)).isEmpty();
        assertThat(rmState.podInfo("pod-purge-1")).isEmpty();
        assertThat(k8s.deleted).containsExactly("pod-purge-1");
        verify(spy, times(1)).notifyPodDead("pod-purge-1");
    }

    @Test
    void acquire_noConfigForever_isBounded() {
        // Given a state that fools the first-seen check (no config is ever written)
        ResourceState fooled = new ResourceState(redisFixture.redis, new RMKeys(RmRuntime.RM_PREFIX), null) {
            @Override
            public boolean hasScopeConfig(String scopeId) {
                return true;
            }
        };
        ResourceOrchestrator orchestrator = new ResourceOrchestrator(fooled, k8s);
        orchestrator.noConfigMaxLoops = 3;
        orchestrator.noConfigBackoffSec = 0.01;
        long t0 = System.nanoTime();

        // When / Then the no_config re-runs end with DeployFailed instead of a hot spin
        assertThatThrownBy(() -> orchestrator.acquire(SCOPE,
            Map.of("main_container", Map.of("name", "agent", "image", "agentserver:1.0")),
            Map.of("max_pods", 2), "req-nc"))
            .isInstanceOf(DeployFailed.class)
            .hasMessageContaining("no pool config");
        assertThat((System.nanoTime() - t0) / 1e9).as("no_config re-runs must exit boundedly").isLessThan(2.0);
    }

    @Test
    void watchOnce_firstPodFails_secondPodStillJudgedDead() {
        // Given two Pods; get_pod of the first throws, the second is dead
        FakeK8sPodClient hiccup = new FakeK8sPodClient() {
            @Override
            public Optional<PodInfo> getPod(String podId, String namespace) {
                if ("pod-a".equals(podId)) {
                    throw new IllegalStateException("simulated apiserver hiccup");
                }
                return super.getPod(podId, namespace);
            }
        };
        SessionManagerFacade spy = mock(SessionManagerFacade.class);
        ResourceSweeper sweeper = sweeper(rmState, hiccup, spy, null);
        for (String[] pod : new String[][] {{"pod-a", "10.42.0.1"}, {"pod-b", "10.42.0.2"}}) {
            rmState.registerPod(pod[0], SCOPE, "http://" + pod[1] + ":8080/sse", pod[1], "default", "ver1",
                "tok-" + pod[0], true, nowTs(), 8080, "/health", false);
        }
        hiccup.deadPods.add("pod-b");

        // When
        sweeper.watchOnce();

        // Then b is cleaned, a stays for the next tick
        assertThat(rmState.podIds(SCOPE)).containsExactly("pod-a");
        verify(spy, times(1)).notifyPodDead("pod-b");
        verify(spy, never()).notifyPodDead("pod-a");
    }

    @Test
    void autoscaleOnce_oneScopeFails_otherScopesStillWarm() {
        // Given two scopes; loading the first one's config fails
        ResourceState flaky = new ResourceState(redisFixture.redis, new RMKeys(RmRuntime.RM_PREFIX), null) {
            @Override
            public Map<String, String> loadScopeConfig(String scopeId) {
                if ("scope-a".equals(scopeId)) {
                    throw new IllegalStateException("simulated redis error");
                }
                return super.loadScopeConfig(scopeId);
            }
        };
        ResourceOrchestrator orchestrator = new ResourceOrchestrator(flaky, k8s);
        ResourceSweeper sweeper = sweeper(flaky, k8s, null, orchestrator);
        for (String sid : List.of("scope-a", "scope-b")) {
            saveConfig(flaky, sid);
        }

        // When
        sweeper.autoscaleOnce();

        // Then the healthy scope is topped up as usual
        assertThat(flaky.idlePods("scope-b")).hasSize(1);
        assertThat(flaky.idlePods("scope-a")).isEmpty();
    }
}
