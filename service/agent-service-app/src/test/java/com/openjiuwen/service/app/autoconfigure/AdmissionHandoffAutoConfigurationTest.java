/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.concurrency.DefaultTaskAdmissionRuntime;
import com.openjiuwen.service.app.concurrency.QuotaReleaseSignal;
import com.openjiuwen.service.app.concurrency.RequestExecutionSignal;
import com.openjiuwen.service.app.concurrency.TaskAdmissionHandoff;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2AProtocolAdapter;
import com.openjiuwen.service.app.controller.a2a.AdmissionReleaseCoordinator;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.AsyncDelegationIntake;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Spring assembly tests for FEAT-163 admission handoff and release-signal wiring.
 */
class AdmissionHandoffAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
            .withBean(ServeOrchestrator.class, () -> mock(ServeOrchestrator.class))
            .withBean(RequestHandler.class, () -> mock(RequestHandler.class));

    private final ApplicationContextRunner orchestratorRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
            .withBean(AgentHandler.class, () -> mock(AgentHandler.class))
            .withBean(ActiveStreamRegistry.class, ActiveStreamRegistry::new);

    @Test
    void exposesCoordinatorAsTaskAdmissionHandoffWithoutInternalRuntimeBean() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(TaskAdmissionHandoff.class);
            assertThat(context.getBean(TaskAdmissionHandoff.class))
                    .isInstanceOf(AdmissionReleaseCoordinator.class);
            assertThat(context).doesNotHaveBean(TaskAdmissionRuntime.class);
            assertThat(context).doesNotHaveBean(DefaultTaskAdmissionRuntime.class);
        });
    }

    @Test
    void exposesAsyncDelegationIntakeBeanFromOrchestrator() {
        orchestratorRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AsyncDelegationIntake.class);
        });
    }

    @Test
    void customLegacyTwoArgExecutorBeanReceivesFirstConfirmationSignal() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        ServeRequest serveRequest = new ServeRequest();
        serveRequest.setConversationId("ctx-1");
        serveRequest.setStream(false);
        serveRequest.setMetadata(Map.of());
        when(adapter.toServeRequest(any())).thenReturn(serveRequest);
        ApplicationContextRunner customRunner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
                .withBean(ServeOrchestrator.class, () -> orchestrator)
                .withBean(RequestHandler.class, () -> mock(RequestHandler.class))
                .withBean(A2AAgentExecutor.class, () -> new A2AAgentExecutor(orchestrator, adapter))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=sync");
        customRunner.run(context -> {
            assertThat(context).hasNotFailed();
            AdmissionReleaseCoordinator coordinator = context.getBean(AdmissionReleaseCoordinator.class);
            RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
            ServerCallContext callContext = new ServerCallContext(UnauthenticatedUser.INSTANCE,
                    new ConcurrentHashMap<>(), Set.of());
            assertThat(coordinator.bindRequestExecution(Optional.empty(),
                    new TaskAdmissionHandoff.ExecutionContext(callContext), signal)).isTrue();
            RequestContext requestContext = mock(RequestContext.class);
            when(requestContext.getTaskId()).thenReturn("task-1");
            when(requestContext.getContextId()).thenReturn("ctx-1");
            when(requestContext.getMetadata()).thenReturn(Map.of());
            when(requestContext.getCallContext()).thenReturn(callContext);

            context.getBean(A2AAgentExecutor.class).execute(requestContext, mock(AgentEmitter.class));

            verify(orchestrator).query(any());
            verify(signal).onStarted();
        });
    }

    @Test
    void coordinatorNotifiesLazilyResolvedQuotaReleaseSignalOnCompensatingRelease() {
        AtomicInteger signals = new AtomicInteger();
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(1);
        when(gate.tryAcquire()).thenReturn(true);
        when(gate.currentCount()).thenReturn(0);

        runner.withBean(TaskAdmissionGate.class, () -> gate)
                .withBean(QuotaReleaseSignal.class, () -> signals::incrementAndGet)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AdmissionReleaseCoordinator coordinator = context.getBean(AdmissionReleaseCoordinator.class);
                    coordinator.release();

                    verify(gate).release();
                    assertThat(signals).hasValue(1);
                    assertThat(coordinator.releaseGeneration()).isEqualTo(1L);
                });
    }
}
