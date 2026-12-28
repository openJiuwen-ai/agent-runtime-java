/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.LifecycleInterruptHandler;
import com.openjiuwen.service.server.agent.RoutingAgentHandler;
import com.openjiuwen.service.server.bootstrap.AgentServerApplication;
import com.openjiuwen.service.spec.lifecycle.AgentInterruptHandler;
import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Boots the AgentServer instance and checks the assembly that lets it reuse the SDK's orchestration.
 *
 * <p>Five facts must hold together: the context starts with the SDK's auto-configurations on the class path,
 * the orchestrator is the SDK's A2A-enabled one, the only {@link AgentHandler} is the routing handler the
 * orchestrator delegates to, the lifecycle interrupt hook is collected by the SDK, and the SDK's REST ingress is
 * switched off while the E2A ingress is up.
 *
 * @since 2026-12-18
 */
@SpringBootTest(classes = AgentServerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"openjiuwen.agent-server.paths.data-directory=target/test-data/boot"})
@AutoConfigureTestRestTemplate
class AgentServerBootTest {
    @Autowired
    private ApplicationContext context;

    @Autowired
    private TestRestTemplate rest;

    @Test
    void orchestratorIsTheSdkOne() {
        ServeOrchestrator orchestrator = context.getBean(ServeOrchestrator.class);
        assertThat(orchestrator).isInstanceOf(A2AEnabledServeOrchestrator.class);
        assertThat(context.getBeansOfType(ServeOrchestrator.class)).hasSize(1);
    }

    @Test
    void thePersonalEditionKeepsNoAgentBetweenRequests() {
        // The personal edition has no tenant to keep agents for: its pool lends a fresh agent to every request
        // and releases it when the request ends, which is what the edition did before the pool existed.
        assertThat(context.getBean(AgentPool.class)).isSameAs(AgentPool.PER_REQUEST);

        AtomicInteger built = new AtomicInteger();
        AgentPool.Disposer<String> disposer = agent -> { };
        AgentPool.Lease<String> first = AgentPool.PER_REQUEST.acquire("", "slot", "variant",
                () -> "agent-" + built.incrementAndGet(), disposer);
        AgentPool.PER_REQUEST.release(first, disposer);
        AgentPool.Lease<String> second = AgentPool.PER_REQUEST.acquire("", "slot", "variant",
                () -> "agent-" + built.incrementAndGet(), disposer);

        assertThat(first.isPooled()).isFalse();
        assertThat(second.isPooled()).isFalse();
        assertThat(second.agent()).isNotEqualTo(first.agent());
        AgentPool.PER_REQUEST.release(second, disposer);
    }

    @Test
    void theOnlyAgentHandlerIsTheRoutingHandler() {
        assertThat(context.getBeansOfType(AgentHandler.class)).containsOnlyKeys("routingAgentHandler");
        assertThat(context.getBean(AgentHandler.class)).isInstanceOf(RoutingAgentHandler.class);
        assertThat(context.getBean(AgentServerHandler.class)).isNotNull();
    }

    @Test
    void theLifecycleInterruptHookIsCollectedByTheSdk() {
        // The SDK gathers every AgentInterruptHandler bean into its lifecycle hooks. The hook only works if
        // it is in that list, not merely present in the context.
        AgentLifecycleHooks hooks = context.getBean(AgentLifecycleHooks.class);

        assertThat(hooks.interruptHandlers()).anyMatch(LifecycleInterruptHandler.class::isInstance);
        assertThat(context.getBeansOfType(AgentInterruptHandler.class)).containsOnlyKeys("lifecycleInterruptHandler");
    }

    @Test
    void sdkRestIngressIsOff() {
        for (String path : new String[] {AgentServicePaths.HEALTH, AgentServicePaths.QUERY_V1,
            AgentServicePaths.RESET_CONVERSATION_V1, AgentServicePaths.SESSIONS}) {
            ResponseEntity<String> response = rest.getForEntity(path, String.class);
            assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @Test
    void e2aIngressIsUp() {
        ResponseEntity<String> health = rest.getForEntity("/api/v1/health", String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);

        // The E2A session list and the SDK session list differ only by the /api/v1 prefix; both must not be
        // served at once, and here only the E2A one is.
        assertThat(rest.getForEntity("/api/v1/sessions", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(AgentServicePaths.SESSIONS, String.class).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
