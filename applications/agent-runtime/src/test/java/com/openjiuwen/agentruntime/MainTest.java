/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import com.openjiuwen.agentruntime.resourcemanager.FakeK8sPodClient;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Tests of the agent_runtime/main.py port (service assembly helpers and job lock key rules) plus the port of
 * tests/test_main_lifecycle.py (resource ownership and the best-effort symmetry of stop).
 *
 * @since 2026-12-18
 */
class MainTest {
    @TempDir
    Path tmp;
    @Test
    void collectRuntimeIdentity_namespaceAndHostnameSet_reportsPod() {
        // Given NAMESPACE and HOSTNAME
        MockEnvironment env = new MockEnvironment().withProperty("NAMESPACE", " ns1 ")
            .withProperty("HOSTNAME", "pod-a");
        // When
        Map<String, Object> identity = new Main(env).collectRuntimeIdentity();
        // Then
        assertThat(identity).containsEntry("namespace", "ns1").containsEntry("pod_name", List.of("pod-a"))
            .containsEntry("hostname", "pod-a");
    }

    @Test
    void collectRuntimeIdentity_podNamespaceOnlyNoHostname_emptyPodList() {
        // Given only POD_NAMESPACE
        MockEnvironment env = new MockEnvironment().withProperty("POD_NAMESPACE", "ns2");
        // When
        Map<String, Object> identity = new Main(env).collectRuntimeIdentity();
        // Then
        assertThat(identity).containsEntry("namespace", "ns2").containsEntry("pod_name", List.of());
        assertThat(identity.get("hostname")).isNull();
    }

    @Test
    void defaultInstanceId_always_hostColonEightHex() {
        // Given / When
        String id = Main.defaultInstanceId();
        // Then
        assertThat(id).matches(".+:[0-9a-f]{8}");
    }

    @Test
    void tickTimeouts_jobNames_matchPython() {
        // Given / When / Then
        assertThat(Main.TICK_TIMEOUTS).containsKeys("sm_sweep", "rm_autoscale", "rm_reclaim", "rm_watch",
            "rm_reconcile", "sys_sample", "sys_eval", "periodic_refresh");
        assertThat(Main.TICK_TIMEOUTS).containsEntry("sm_sweep", 30).containsEntry("sys_eval", 120)
            .containsEntry("periodic_refresh", 300);
    }

    @Test
    void metaStem_taggedOrPlainKeys_keepOrWrap() {
        // Given / When / Then
        assertThat(JobRunner.metaStem("p{agent_runtime:job:x}")).isEqualTo("p{agent_runtime:job:x}");
        assertThat(JobRunner.metaStem("lock:sm_sweep")).isEqualTo("{lock:sm_sweep}");
    }

    @Test
    void metaStem_brokenBraces_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> JobRunner.metaStem("{}abc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JobRunner.metaStem("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JobRunner.metaStem("foo{bar")).isInstanceOf(IllegalArgumentException.class);
    }

    // ---------------------------------------------------------------- test_main_lifecycle.py

    @Test
    void startStop_sharedDbHandler_connectedAndDisconnectedExactlyOnce() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a context over an unconnected DB handler (the RM side must not own it again)
            SQLiteHandler db = spy(new SQLiteHandler(tmp.resolve("lifecycle.db").toString()));
            OrchestratorSystemContext ctx = rt.systemContext(db, "life-1");
            // When the whole lifecycle runs
            ctx.start();
            assertThat(ctx.isRunning()).isTrue();
            ctx.stop();
            // Then the shared handler saw exactly one connect and one disconnect
            verify(db, times(1)).connect();
            verify(db, times(1)).disconnect();
            assertThat(ctx.isRunning()).isFalse();
        }
    }

    @Test
    void stop_k8sCloseFails_sharedResourcesStillReleased() {
        // Given a pod client whose close fails (the Java RM context owns nothing; the failing step of the
        // stop cascade is the pod client)
        FakeK8sPodClient k8s = spy(new FakeK8sPodClient());
        doThrow(new IllegalStateException("simulated close failure")).when(k8s).close();
        try (IntegrationRuntime rt = IntegrationRuntime.withK8s(k8s)) {
            SQLiteHandler db = spy(new SQLiteHandler(tmp.resolve("lifecycle2.db").toString()));
            OrchestratorSystemContext ctx = rt.systemContext(db, "life-2");
            ctx.start();
            // When: does not raise
            ctx.stop();
            // Then the SM context still released the shared DB
            verify(db, times(1)).disconnect();
            assertThat(ctx.isRunning()).isFalse();
        }
    }

    @Test
    void jobsSnapshot_started_everyJobWithIntervalTimeoutAndLeader() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            OrchestratorSystemContext ctx = rt.systemContext(new SQLiteHandler(tmp.resolve("jobs.db").toString()),
                "life-3");
            ctx.start();
            try {
                // When
                List<Map<String, Object>> jobs = ctx.jobsSnapshot();
                // Then: the 8 jobs of _build_jobs in order, with interval / timeout / leader entries
                assertThat(jobs).extracting(j -> j.get("name")).containsExactly("sm_sweep", "rm_autoscale",
                    "rm_reclaim", "rm_watch", "rm_reconcile", "sys_sample", "sys_eval", "periodic_refresh");
                for (Map<String, Object> job : jobs) {
                    assertThat(job).containsKeys("interval_sec", "tick_timeout_sec", "leader");
                    assertThat(job.get("tick_timeout_sec")).isEqualTo(Main.TICK_TIMEOUTS.get(job.get("name")));
                }
            } finally {
                ctx.stop();
            }
        }
    }
}
