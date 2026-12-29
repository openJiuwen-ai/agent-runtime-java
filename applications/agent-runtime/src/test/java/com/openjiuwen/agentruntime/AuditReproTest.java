/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.IntegrationRuntime.SCOPE;
import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static com.openjiuwen.agentruntime.IntegrationRuntime.scope;
import static com.openjiuwen.agentruntime.IntegrationRuntime.splitSyncPayload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.openjiuwen.agentruntime.resourcemanager.FakeK8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.Models;
import com.openjiuwen.agentruntime.resourcemanager.PodDeployInfo;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.PoolConfigPush;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;

/**
 * Port of tests/integration/test_audit_repro.py.
 *
 * <p>Audit proving ground (2026-08-27 full sweep): every static audit hypothesis is checked through the real
 * flow - only real business paths (config_sync / route / touch / real background ticks), short TTLs expiring
 * naturally, no rewound pointers and no hand-edited Redis keys; race windows are controlled by scheduling or
 * fault injection around the injection point, the business logic under test is unchanged. Each test asserts the
 * expected correct behaviour (all hypotheses are fixed; the file is a regression net). C7/C9 were removed with
 * the 2026-09 scenario F fast-fail.
 *
 * @since 2026-12-18
 */
class AuditReproTest {
    private static Map<String, Object> tpl(Object... overrides) {
        Map<String, Object> base = IntegrationRuntime.defaultTemplate("tpl-1");
        base.putAll(map(overrides));
        return base;
    }

    /** Full push payload: one template plus one catch-all scope. */
    private static Map<String, Object> syncPayload(Map<String, Object> template) {
        return splitSyncPayload(List.of(template),
            List.of(scope(SCOPE, 0, (String) template.get("template_id"), "")));
    }

    // -------------------------------------------------------------- C1: 409 sunset misjudgement

    @Test
    void c1a_syncAfterNaturalIdle_minIdle0_succeeds() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a pod that served traffic and turned idle naturally (legal intermediate state, no sunset)
            rt.seedTemplate(map("session_ttl", 1, "pod_ttl", 30));
            rt.route("sess_1");
            String pod = rt.naturalIdle(1600);
            assertThat(rt.smState.scopePodIds(SCOPE)).doesNotContain(pod);
            assertThat(rt.smState.registeredPods()).contains(SCOPE + ":" + pod);
            // When a pure class B change is pushed
            Map<String, Object> result = rt.configStore.configSync(syncPayload(tpl("session_ttl", 2)));
            // Then it is not misjudged as an unfinished sunset (409)
            assertThat(result).containsEntry("ok", true);
        }
    }

    @Test
    void c1b_minIdleProtectedPod_doesNotBlockSyncForever() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a warm pod protected by the min_idle floor, idle beyond pod_ttl
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 1, "pod_ttl", 2));
            rt.rmSweeper.autoscaleOnce();
            rt.route("sess_1");
            String pod = rt.naturalIdle(1600);
            IntegrationRuntime.sleep(2500);
            for (int i = 0; i < 3; i++) {
                rt.rmSweeper.reclaimOnce();
            }
            assertThat(rt.rmState.idlePods(SCOPE)).as("precondition: floor protection").containsExactly(pod);
            // When
            Map<String, Object> result = rt.configStore.configSync(
                syncPayload(tpl("min_idle_pods", 1, "session_ttl", 2)));
            // Then
            assertThat(result).containsEntry("ok", true);
        }
    }

    // -------------------------------------------------------------- C2: version-blind warm pool

    @Test
    void c2_classAChange_warmPoolRenewed() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given max_pods=1 (cc=2/pc=2) and one v1 warm pod
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 60, "pod_ttl", 2, "scope_concurrency", 2,
                "pod_concurrency", 2));
            rt.rmSweeper.autoscaleOnce();
            assertThat(rt.rmState.idlePods(SCOPE)).hasSize(1);
            // When a class A change lands and real ticks run with natural aging
            rt.configStore.configSync(syncPayload(tpl("agent_image", "agentserver:2.0", "min_idle_pods", 1,
                "session_ttl", 60, "pod_ttl", 2, "scope_concurrency", 2, "pod_concurrency", 2)));
            for (int i = 0; i < 4; i++) {
                rt.rmSweeper.autoscaleOnce();
                rt.rmSweeper.reclaimOnce();
                IntegrationRuntime.sleep(800);
            }
            // Then new traffic is served and a new-version warm pod was deployed
            Map<String, Object> result = rt.route("sess_new");
            assertThat((String) result.get("pod_id")).isNotEmpty();
            assertThat(rt.k8s.deployedSpecs.size()).isGreaterThanOrEqualTo(2);
        }
    }

    // -------------------------------------------------------------- C3: probe kills old pods

    /**
     * Probe decided by (ip, port, path): each pod remembers the (sse_port, health_path) baked at deploy; a probe
     * with other parameters fails (real AgentServer contract: wrong path/port = 404 / connection refused).
     */
    static final class VersionedProbeK8s extends FakeK8sPodClient {
        final Map<String, List<Object>> probeTargets = new ConcurrentHashMap<>();

        @Override
        public PodDeployInfo deploy(Map<String, Object> podSpec) {
            PodDeployInfo info = super.deploy(podSpec);
            Object port = podSpec.get("sse_port");
            Object path = podSpec.get("health_path");
            probeTargets.put(info.podIp(), List.of(
                port == null || "".equals(port) ? 8080 : Integer.parseInt(String.valueOf(port)),
                path == null || "".equals(path) ? "/health" : String.valueOf(path)));
            return info;
        }

        @Override
        public boolean probeHealth(String podIp, int ssePort, String healthPath, double timeout) {
            return List.of(ssePort, healthPath).equals(probeTargets.get(podIp));
        }
    }

    @Test
    void c3_healthPathChange_activeSessionsSpared() {
        try (IntegrationRuntime rt = IntegrationRuntime.withK8s(new VersionedProbeK8s())) {
            // Given an old pod with an active session
            rt.seedTemplate(map("session_ttl", 60));
            rt.route("sess_1");
            // When health_path changes (class A) and the watch probes twice (2 failures = half dead)
            rt.configStore.configSync(syncPayload(tpl("health_path", "/api/v1/health", "session_ttl", 60)));
            rt.rmSweeper.watchOnce();
            rt.rmSweeper.watchOnce();
            // Then the old pod is probed with its own baked parameters and survives
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(1);
            assertThat(rt.orchestrator.touch("sess_1")).isTrue();
        }
    }

    // -------------------------------------------------------------- C4: orphan physical pods

    @Test
    void c4a_failedDeploy_noPhysicalPodLeft() {
        FakeK8sPodClient k8s = new FakeK8sPodClient();
        k8s.setFailAfterCreate(1);
        try (IntegrationRuntime rt = IntegrationRuntime.withK8s(k8s)) {
            // Given create succeeds but the pod never becomes Ready
            rt.seedTemplate(map("ready_timeout", 1));
            // When
            assertThatThrownBy(() -> rt.route("sess_1")).isInstanceOfAny(NoPodAvailable.class, DeployFailed.class);
            // Then the upper layer deleted the physical pod
            assertThat(k8s.listPods("default", Models.POD_LABEL_SELECTOR)).isEmpty();
        }
    }

    /** Cancellation model: the pod is created, deploy hangs in the wait-for-Ready window (interruptible). */
    static final class HangAfterCreateK8s extends FakeK8sPodClient {
        @Override
        public PodDeployInfo deploy(Map<String, Object> podSpec) {
            PodDeployInfo info = super.deploy(podSpec);
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException exc) {
                // Same cleanup contract as RealK8sPodClient.deploy: delete what was created, then propagate
                delete(info.podId(), info.namespace());
                Thread.currentThread().interrupt();
                CancellationException cancelled = new CancellationException("deploy cancelled");
                cancelled.initCause(exc);
                throw cancelled;
            }
            return info;
        }
    }

    @Test
    void c4b_cancelledDeploy_noPhysicalPodLeft() throws InterruptedException {
        HangAfterCreateK8s k8s = new HangAfterCreateK8s();
        try (IntegrationRuntime rt = IntegrationRuntime.withK8s(k8s)) {
            rt.seedTemplate(Map.of());
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    rt.route("sess_1");
                } catch (RuntimeException exc) {
                    failure.set(exc);
                }
            }, "c4b-route");
            // Given the pod is created and deploy hangs in the wait window
            worker.start();
            IntegrationRuntime.sleep(300);
            // When the request is cancelled (Python task.cancel())
            worker.interrupt();
            worker.join(10_000);
            // Then the Redis placeholder is cleared and no physical pod leaks
            assertThat(worker.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(CancellationException.class);
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
            assertThat(k8s.listPods("default", Models.POD_LABEL_SELECTOR)).isEmpty();
        }
    }

    // -------------------------------------------------------------- C5: REGISTER step leaks the placeholder

    @Test
    void c5_registerFailure_slotNotConsumedForever() {
        AtomicBoolean armed = new AtomicBoolean(true);
        try (IntegrationRuntime rt = IntegrationRuntime.decorated(sm -> sm, rm -> {
            ResourceState spied = spy(rm);
            doAnswer(inv -> {
                if (armed.compareAndSet(true, false)) {
                    throw new IllegalStateException("redis hiccup at REGISTER step");
                }
                return inv.callRealMethod();
            }).when(spied).registerPod(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyBoolean(), anyLong(), any(), any(), anyBoolean());
            return spied;
        })) {
            // Given max_pods=2 and one REGISTER failure (deploy succeeded)
            rt.seedTemplate(map("scope_concurrency", 2, "pod_concurrency", 1));
            assertThatThrownBy(() -> rt.route("sess_1")).isInstanceOf(RuntimeException.class);
            // When
            rt.route("sess_2");
            Map<String, Object> result = rt.route("sess_3");
            // Then the pool still scales to max_pods=2 (no phantom placeholder)
            assertThat((String) result.get("pod_id")).isNotEmpty();
        }
    }

    // -------------------------------------------------------------- C6: dead pod idempotent replay

    @Test
    void c6_deadPod_notReplayedToRetryingClient() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a routed session whose pod dies (watch -> PURGE + notify)
            rt.seedTemplate(map("session_ttl", 60));
            String deadPod = (String) rt.route("sess_1", "grp", "req-1").get("pod_id");
            rt.k8s.deadPods.add(deadPod);
            rt.rmSweeper.watchOnce();
            assertThat(rt.smState.registeredPods()).doesNotContain(SCOPE + ":" + deadPod);
            // When the gateway retries the same request id
            Map<String, Object> retry = rt.route("sess_1", "grp", "req-1");
            // Then the dead pod is not replayed
            assertThat(retry.get("pod_id")).isNotEqualTo(deadPod);
        }
    }

    // -------------------------------------------------------------- C8: refresh spin

    @Test
    void c8_affinityPodInfoCleaned_rebindsWithoutSpinning() throws InterruptedException {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given the notify_pod_dead window driven in its real order: evict the enumerated session, a new
            // session lands on the pod inside the window, then cleanup_pod closes it
            rt.seedTemplate(map("session_ttl", 60));
            String doomed = (String) rt.route("sess_1").get("pod_id");
            rt.smState.evict("sess_1");
            rt.route("sess_2");
            rt.smState.cleanupPod(SCOPE, doomed);
            // When the session routes again (bounded: a hot loop would never finish)
            AtomicReference<Object> box = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    box.set(rt.route("sess_2"));
                } catch (RuntimeException exc) {
                    box.set(exc);
                }
            }, "c8-route");
            worker.setDaemon(true);
            worker.start();
            worker.join(15_000);
            // Then it returns normally
            assertThat(worker.isAlive()).as("refresh branch spins forever").isFalse();
            assertThat(box.get()).isInstanceOf(Map.class);
        }
    }

    // -------------------------------------------------------------- C10: validation gaps

    @Test
    void c10a_malformedIntField_rejected400() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            rt.seedTemplate(Map.of());
            assertThatThrownBy(() -> rt.configStore.configSync(syncPayload(tpl("session_ttl", "abc"))))
                .isInstanceOf(InvalidParams.class);
        }
    }

    @Test
    void c10b_zeroPodConcurrency_rejected() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            rt.seedTemplate(Map.of());
            assertThatThrownBy(() -> rt.configStore.configSync(syncPayload(tpl("pod_concurrency", 0))))
                .isInstanceOf(InvalidParams.class);
        }
    }

    // -------------------------------------------------------------- C11: phantom scope

    @Test
    void c11_deletedScopeDrain_convergesAfterPushFailure() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given two scopes, the auxiliary one with min_idle=1
            Map<String, Object> aux = tpl("min_idle_pods", 1);
            aux.put("template_id", "tpl-aux");
            rt.configStore.configSync(splitSyncPayload(List.of(tpl(), aux),
                List.of(scope(SCOPE, 0, "tpl-1", ""), scope("scope-aux", 1, "tpl-aux", ""))));
            // When the drain push (pool without spec, min_idle=0) is lost once while scope-aux is deleted
            PoolConfigPush original = rt.push();
            rt.setPush((scopeId, pool, podSpec) -> {
                if (Integer.valueOf(0).equals(pool.get("min_idle_pods")) && podSpec == null) {
                    rt.setPush(original); // fail only once
                    throw new IllegalStateException("drain push lost (rolling restart)");
                }
                original.push(scopeId, pool, podSpec);
            });
            rt.configStore.configSync(syncPayload(tpl()));
            // And later syncs with the same payload run
            for (int i = 0; i < 2; i++) {
                rt.configStore.configSync(syncPayload(tpl()));
                rt.rmSweeper.autoscaleOnce();
                IntegrationRuntime.sleep(50);
            }
            // Then the phantom scope drained
            assertThat(rt.rmState.podCount("scope-aux")).isZero();
        }
    }

    // -------------------------------------------------------------- C12: retry skips the sunset

    @Test
    void c12_sunsetStepFailed_retryRemovesStaleVersionPod() {
        AtomicBoolean armed = new AtomicBoolean(false);
        try (IntegrationRuntime rt = IntegrationRuntime.decorated(sm -> {
            SessionState spied = spy(sm);
            // Fail once inside the version convergence step (Python patches ConfigStore._soft_remove_stale_pods)
            doAnswer(inv -> {
                if (calledFrom("softRemoveStalePods") && armed.compareAndSet(true, false)) {
                    throw new IllegalStateException("crash between DB write and sunset sweep");
                }
                return inv.callRealMethod();
            }).when(spied).scopePodIds(anyString());
            return spied;
        }, rm -> rm)) {
            // Given
            rt.seedTemplate(map("session_ttl", 60));
            String oldPod = (String) rt.route("sess_1").get("pod_id");
            Map<String, Object> aChange = tpl("agent_image", "agentserver:2.0", "session_ttl", 60);
            armed.set(true);
            assertThatThrownBy(() -> rt.configStore.configSync(syncPayload(aChange)))
                .isInstanceOf(IllegalStateException.class);
            // When the same payload is retried
            Map<String, Object> retry = rt.configStore.configSync(syncPayload(aChange));
            assertThat(retry).containsEntry("ok", true);
            // Then the old-version pod takes no new traffic (pod_cc=2: it would be chosen if still a candidate)
            assertThat(rt.route("sess_2").get("pod_id")).isNotEqualTo(oldPod);
        }
    }

    private static boolean calledFrom(String methodName) {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            if (methodName.equals(frame.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------- C13: URL composition

    @Test
    void c13_ssePathWithoutLeadingSlash_validUrl() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            try {
                rt.seedTemplate(map("sse_path", "api/v1/stream"));
            } catch (InvalidParams exc) {
                return; // rejected at push time = the problem does not exist
            }
            URI url = URI.create((String) rt.route("sess_1").get("pod_sse_url"));
            assertThat(url.getPort()).as(url.toString()).isEqualTo(8080);
            assertThat(url.getPath()).as(url.toString()).isEqualTo("/api/v1/stream");
        }
    }
}
