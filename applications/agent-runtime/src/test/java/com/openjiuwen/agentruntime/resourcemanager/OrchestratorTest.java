/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Parity checks of agent_runtime/resource_manager/orchestrator.py that the ported Python tests do not cover
 * directly: the stored routing-mode declaration bytes and the routing-mode guards.
 *
 * @since 2026-12-18
 */
class OrchestratorTest {

    private static final String SCOPE = "scope-ext";

    private static final long NOW = 1_700_000_000L;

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

    private ResourceOrchestrator orchestrator(String deployMode) {
        return new ResourceOrchestrator(rmState, k8s,
            new ResourceOrchestrator.Options(null, null, deployMode, null),
            Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
    }

    private void saveTemplate() {
        Map<String, Object> main = new LinkedHashMap<>();
        main.put("name", "agent");
        main.put("image", "agentserver:1.0");
        main.put("ports", List.of(Map.of("name", "sse", "container_port", 8080)));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("main_container", main);
        spec.put("namespace", "default");
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("min_idle_pods", 0);
        cfg.put("max_pods", 2);
        cfg.put("deploy_ver", "ver1");
        cfg.put("pod_spec_json", JsonColumnCodec.dumps(spec));
        rmState.saveScopeConfig(SCOPE, cfg);
    }

    @Test
    void registerPods_nonAsciiHost_declarationStoredLikePythonEnsureAsciiFalse() {
        // Given a routing-mode orchestrator and a scope with a template
        saveTemplate();
        ResourceOrchestrator orch = orchestrator("routing");

        // When a Pod with a non-ASCII host is declared
        Map<String, Object> result = orch.registerPods(SCOPE,
            List.of(Map.of("name", "pod-0", "host", "h\u00f6st.svc")));

        // Then the declaration is byte-identical to Python json.dumps(..., ensure_ascii=False)
        assertThat(rmState.declaredEntries(SCOPE))
            .containsEntry("pod-0", "{\"host\": \"h\u00f6st.svc\", \"declared_ts\": " + NOW + "}");
        assertThat(result.get("scope_id")).isEqualTo(SCOPE);
        assertThat((List<?>) result.get("registered")).hasSize(1);
    }

    @Test
    void registerPods_fullMode_rejectedWithPythonMessage() {
        // Given a full-mode orchestrator
        ResourceOrchestrator orch = orchestrator("full");

        // When / Then register_pods is rejected with the Python message
        assertThatThrownBy(() -> orch.registerPods(SCOPE, List.of(Map.of("name", "p", "host", "h"))))
            .isInstanceOf(InvalidParams.class)
            .hasMessage("register_pods is only available in routing deploy mode "
                + "(AGENT_RUNTIME_DEPLOY_MODE=routing)");
    }

    @Test
    void registerPods_hostWithSlash_rejectedWithRepr() {
        // Given a routing-mode orchestrator
        ResourceOrchestrator orch = orchestrator("routing");

        // When / Then a host with a slash is rejected, quoting it like Python repr()
        assertThatThrownBy(() -> orch.registerPods(SCOPE, List.of(Map.of("name", "p", "host", "a/b"))))
            .isInstanceOf(InvalidParams.class)
            .hasMessage("host must be a bare hostname (no spaces/slashes): 'a/b'");
    }

    @Test
    void cleanup_routingMode_rejected() {
        // Given a routing-mode orchestrator
        ResourceOrchestrator orch = orchestrator("routing");

        // When / Then cleanup is disabled (customer-managed Pods)
        assertThatThrownBy(() -> orch.cleanup(null, null))
            .isInstanceOf(InvalidParams.class)
            .hasMessageStartingWith("cleanup is disabled in routing deploy mode");
    }
}
