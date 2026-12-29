/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.openjiuwen.agentruntime.NoPodAvailable;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * Port of tests/integration/test_acquire_progress.py.
 *
 * <p>A completed acquire is not a reservation for the requesting session (#4406).
 *
 * @since 2026-12-18
 */
class AcquireProgressTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    /**
     * Python {@code _bound_placement}: wraps route_place so that a route that keeps replaying an unusable
     * acquire result fails instead of spinning.
     */
    private static SessionState boundPlacement(SmRuntimeFixture rt) {
        SessionState state = spy(rt.smState);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            assertThat(calls.incrementAndGet())
                .as("route repeatedly replays an unusable acquire result").isLessThanOrEqualTo(16);
            return inv.callRealMethod();
        }).when(state).routePlace(anyString(), anyString(), anyLong(), anyLong(), anyLong(), anyLong(), anyLong(),
            anyLong());
        return state;
    }

    private static Map<String, Object> route(SessionOrchestrator orchestrator, String sessionId, String requestId) {
        return orchestrator.route(requestId == null ? "req-" + sessionId : requestId, sessionId, "grp", "bot",
            "user");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void route_acquiredPodFilledBeforePlacement_progresses(boolean refresh, boolean retry) {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(map("scope_concurrency", 6, "pod_concurrency", 2));
            Map<String, Object> old = null;
            if (refresh) {
                old = rt.route("old");
                rt.configStore.configRefresh();
            }
            Template template = rt.configStore.resolve("user", "grp", "bot").getValue();
            // The target's acquire succeeds, but concurrent routes claim both slots before the target executes
            // its next placement arbitration.
            Map<String, String> acquired = rt.rmFacade.acquire(SCOPE, template.deploySubset(),
                template.poolConfig(), "target-request");
            String acquiredPod = acquired.get("pod_id");
            rt.smState.registerPod(SCOPE, acquiredPod, acquired.get("pod_sse_url"), template.deployVer());
            for (String sid : new String[] {"competitor-1", "competitor-2"}) {
                assertThat(rt.route(sid).get("pod_id")).isEqualTo(acquiredPod);
            }
            SessionState bounded = boundPlacement(rt);
            SessionOrchestrator orchestrator = rt.newOrchestrator(bounded, rt.rmFacade);
            int deployed = -1;
            if (retry) {
                AtomicBoolean interrupt = new AtomicBoolean(true);
                doAnswer(inv -> {
                    if (interrupt.get() && !acquiredPod.equals(inv.getArgument(1))) {
                        throw new RedisConnectionFailureException("lost after acquire, before SM registration");
                    }
                    return inv.callRealMethod();
                }).when(bounded).registerPod(anyString(), anyString(), anyString(), any());
                assertThatThrownBy(() -> route(orchestrator, "target", "target-request"))
                    .isInstanceOf(RedisConnectionFailureException.class);
                deployed = rt.k8s.pods.size();
                interrupt.set(false);
            }
            // When
            Map<String, Object> result = assertTimeoutPreemptively(TIMEOUT,
                () -> route(orchestrator, "target", "target-request"));
            // Then: a different pod, no duplicate deploys, replay stable
            assertThat(result.get("pod_id")).isNotEqualTo(acquiredPod);
            if (retry) {
                assertThat(rt.k8s.pods).hasSize(deployed);
            }
            int podCount = rt.k8s.pods.size();
            assertThat(route(orchestrator, "target", "target-request")).isEqualTo(result);
            assertThat(rt.k8s.pods).hasSize(podCount);
            for (String sid : new String[] {"competitor-1", "competitor-2"}) {
                assertThat(route(orchestrator, sid, null).get("pod_id")).isEqualTo(acquiredPod);
            }
            if (refresh) {
                // The old session keeps its binding across refresh and the new acquire.
                assertThat(rt.smState.sessionHash("old").get("pod_id")).isEqualTo(old.get("pod_id"));
            }
        }
    }

    @Test
    void route_cachedAcquireCannotProgress_reportsCapacity() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: direct orchestrator calls bypass handler idempotency; reuse the request id deliberately to
            // exercise RM acquire's cached result for a now-full pod
            rt.seedTemplate(map("scope_concurrency", 6, "pod_concurrency", 2));
            Map<String, Object> first = rt.route("competitor-1", "grp", "target-request");
            rt.route("competitor-2");
            // Physical pool is full even though the SM candidate count has room.
            rt.redis.opsForHash().put(rt.rmState.k().scopeConfig(SCOPE), "max_pods", "1");
            SessionOrchestrator orchestrator = rt.newOrchestrator(boundPlacement(rt), rt.rmFacade);
            // When / Then
            assertThatThrownBy(() -> assertTimeoutPreemptively(TIMEOUT,
                () -> route(orchestrator, "target", "target-request")))
                .isInstanceOf(NoPodAvailable.class);
            assertThat(rt.k8s.pods).hasSize(1);
            assertThat(route(orchestrator, "competitor-1", null).get("pod_id")).isEqualTo(first.get("pod_id"));
        }
    }
}
