/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Port of agent_runtime/tests/integration/test_sunset_drain.py.
 *
 * <p>Graceful drain window of the config_refresh / config_sync class-A sunset (2026-09-17). Sunset Pods keep
 * drain_until = sunset + session_ttl; meanwhile bound sessions keep being served (route affinity and touch
 * only check pod:info, not the candidate set); a max_pods surge margin of +1 gives the replacement Pod a slot;
 * once the drain is collected reclaim DELetes drain_until and ends the surge precisely. Real business paths,
 * no clock rewinding (the crash injection of the fallback case only deletes the drain key).
 *
 * @since 2026-12-18
 */
class SunsetDrainTest {

    private static final String SCOPE = "scope-main";

    @TempDir
    Path tmp;

    private RmRuntime runtime;

    @BeforeEach
    void setUp() {
        runtime = RmRuntime.start(tmp);
    }

    @AfterEach
    void tearDown() {
        runtime.close();
    }

    private static Map<String, Object> overrides(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private String podOf(String sessionId) {
        return (String) runtime.route(sessionId).get("pod_id");
    }

    @Test
    void configRefresh_drainWindow_keepsServingSessions() {
        // Given a routed session and a refresh (sunset + drain epoch stamp)
        runtime.seedTemplate(overrides("min_idle_pods", 0, "session_ttl", 60, "pod_ttl", 60));
        String pod = podOf("sess_1");
        runtime.configStore.configRefresh();
        assertThat(runtime.rmState.drainUntil(SCOPE)).isPresent();

        // When the session keeps routing / touching
        // Then affinity hits the old Pod (candidate set not consulted) and touch keeps it alive
        assertThat(podOf("sess_1")).isEqualTo(pod);
        assertThat(runtime.orchestrator.touch("sess_1")).isTrue();

        // When reconcile + reclaim run inside the window (much shorter than session_ttl=60)
        runtime.rmSweeper.reconcileOnce();
        runtime.rmSweeper.reclaimOnce();

        // Then the old Pod is not reclaimed and the epoch is still active
        assertThat(runtime.rmState.allPodIds()).contains(pod);
        assertThat(runtime.rmState.drainUntil(SCOPE)).isPresent();
    }

    @Test
    void configRefresh_surgeMargin_fundsReplacementUnderMaxPods() {
        // Given ceil(2/2)=1 slot taken by a busy Pod, SM still admits a second concurrent session
        runtime.seedTemplate(overrides("min_idle_pods", 0, "scope_concurrency", 2, "pod_concurrency", 2,
            "session_ttl", 60, "pod_ttl", 60));
        String oldPod = podOf("sess_1");
        runtime.configStore.configRefresh(); // sunset the old Pod + activate the surge

        // When a new session (no binding) arrives: no warm Pod -> need_deploy; total=1 >= max_pods=1
        String newPod = podOf("sess_2");

        // Then only the surge cap=2 lets the deploy through
        assertThat(newPod).isNotEqualTo(oldPod);
        assertThat(runtime.rmState.allPodIds()).hasSize(2);
        // And the old session stays on the old Pod; the drain epoch is not finished (surge continues)
        assertThat(podOf("sess_1")).isEqualTo(oldPod);
        assertThat(runtime.rmState.drainUntil(SCOPE)).isPresent();
    }

    @Test
    void configSync_classBPush_doesNotExtendDrainWindow() {
        // Given an epoch stamped by the first cause (refresh bump)
        runtime.seedTemplate(overrides("min_idle_pods", 0, "session_ttl", 60, "pod_ttl", 60));
        runtime.route("sess_1");
        runtime.configStore.configRefresh();
        Optional<Long> before = runtime.rmState.drainUntil(SCOPE);
        assertThat(before).isPresent();

        // When a class-B push (only pod_ttl changes) arrives
        Map<String, Object> template = overrides("template_id", "tpl-1", "agent_image", "agentserver:1.0",
            "namespace", "default", "scope_concurrency", 3, "pod_concurrency", 2, "session_ttl", 60,
            "pod_ttl", 99, "min_idle_pods", 0);
        runtime.configStore.configSync(RmRuntime.splitSyncPayload(List.of(template),
            List.of(RmRuntime.scope(SCOPE, "tpl-1"))));

        // Then the window does not move
        assertThat(runtime.rmState.drainUntil(SCOPE)).isEqualTo(before);
    }

    @Test
    void reclaimOnce_missingDrainKey_fallsBackToImmediate() {
        // Given a sunset Pod released into idle (stale)
        runtime.seedTemplate(overrides("min_idle_pods", 0, "session_ttl", 60, "pod_ttl", 60));
        String pod = podOf("sess_1");
        runtime.configStore.configRefresh();
        runtime.rmSweeper.reconcileOnce();

        // When the drain key vanished (crash injection: the remains after the key TTL fallback) and reclaim runs
        runtime.rmState.clearDrainUntil(SCOPE);
        runtime.rmSweeper.reclaimOnce();

        // Then the stale Pod is reclaimed at once (the gate converges, never a permanent 409)
        assertThat(runtime.rmState.allPodIds()).doesNotContain(pod);
    }
}
