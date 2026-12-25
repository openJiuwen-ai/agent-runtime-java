/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

/**
 * Verifies that {@link PooledCoreRunnerLifecycle} starts the process Runner once and rejects late attaches.
 */
class PooledCoreRunnerLifecycleTest {

    @Test
    void startsTheSharedRunnerOnceAcrossSeveralEntriesAndStopsOnce() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);
            lifecycle.attach(handler(registrar, "agent-1"));
            lifecycle.attach(handler(registrar, "agent-2"));
            lifecycle.close();
            lifecycle.close();
            runner.verify(() -> Runner.start(), times(1));
        }
    }

    @Test
    void rejectsAnAttachAfterClose() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);
            lifecycle.close();
            assertThrows(IllegalStateException.class,
                    () -> lifecycle.attach(handler(registrar, "agent-1")));
            runner.verify(() -> Runner.start(), times(0));
        }
    }

    @Test
    void closeWithoutAnyAttachNeverTouchesTheRunner() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);
            lifecycle.close();
            runner.verifyNoInteractions();
        }
    }

    @Test
    void installsTheMcpClientProvidersWithoutStartingTheRunner() {
        ExternalSvcAdapterRegistrar registrar = mock(ExternalSvcAdapterRegistrar.class);
        try (var runner = mockStatic(Runner.class)) {
            new PooledCoreRunnerLifecycle(registrar).installMcpClientProviders();
            verify(registrar).registerTo(null);
            verifyNoMoreInteractions(registrar);
            runner.verifyNoInteractions();
        }
    }

    @Test
    void rejectsAMissingRegistrar() {
        assertThrows(NullPointerException.class, () -> new PooledCoreRunnerLifecycle(null));
    }

    @Test
    void appliesTheMiddlewareRegistrarBeforeTheRunnerStarts() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        // The mock for Runner.start() records that the Runner has started, so the registrar can tell
        // whether it ran before or after that moment.
        boolean[] started = {false};
        boolean[] appliedBeforeStart = {false};
        MiddlewareAdapterRegistrar middleware = config -> {
            appliedBeforeStart[0] = !started[0];
        };
        try (var runner = mockStatic(Runner.class)) {
            runner.when(Runner::start).thenAnswer(invocation -> {
                started[0] = true;
                return null;
            });
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(middleware, registrar);
            lifecycle.attach(handler(registrar, "agent-1"));
            assertTrue(started[0], "the Runner should have been started");
            assertTrue(appliedBeforeStart[0], "the middleware configuration should be applied before the start");
            lifecycle.close();
        }
    }

    @Test
    void appliesTheMiddlewareRegistrarOnlyForTheFirstEntry() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        MiddlewareAdapterRegistrar middleware = mock(MiddlewareAdapterRegistrar.class);
        try (var runner = mockStatic(Runner.class)) {
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(middleware, registrar);
            lifecycle.attach(handler(registrar, "agent-1"));
            lifecycle.attach(handler(registrar, "agent-2"));
            lifecycle.close();
            verify(middleware, times(1)).applyToRunnerConfig(any(RunnerConfig.class));
        }
    }

    @Test
    void runsWithoutAMiddlewareRegistrar() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(null, registrar);
            lifecycle.attach(handler(registrar, "agent-1"));
            lifecycle.close();
            runner.verify(() -> Runner.start(), times(1));
        }
    }

    @Test
    void releasesTheSessionOfAStartedRunner() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            runner.when(() -> Runner.release("session-1")).thenReturn(CompletableFuture.completedFuture(null));
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);
            lifecycle.attach(handler(registrar, "agent-1"));

            lifecycle.releaseSession("session-1");

            runner.verify(() -> Runner.release("session-1"), times(1));
            lifecycle.close();
        }
    }

    @Test
    void releaseOfAnUnstartedLifecycleNeverTouchesTheRunner() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            // No attach, so no Runner was ever started in this process.
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);

            lifecycle.releaseSession("session-1");

            runner.verifyNoInteractions();
        }
    }

    @Test
    void doesNotPropagateAFailedRelease() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            // Core reports the failure only on the returned stage, after the removal ran on its own thread.
            runner.when(() -> Runner.release("session-1"))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("store unreachable")));
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);
            lifecycle.attach(handler(registrar, "agent-1"));

            assertDoesNotThrow(() -> lifecycle.releaseSession("session-1"));

            runner.verify(() -> Runner.release("session-1"), times(1));
            lifecycle.close();
        }
    }

    @Test
    void releasesNothingAfterClose() {
        ExternalSvcAdapterRegistrar registrar = ExternalSvcAdapterRegistrar.noop();
        try (var runner = mockStatic(Runner.class)) {
            PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(registrar);
            lifecycle.attach(handler(registrar, "agent-1"));
            lifecycle.close();

            lifecycle.releaseSession("session-1");

            runner.verify(() -> Runner.release("session-1"), times(0));
        }
    }

    private static HistoryAwareCoreAgentHandler handler(ExternalSvcAdapterRegistrar registrar, String agentId) {
        return new HistoryAwareCoreAgentHandler(mock(DeepAgent.class), registrar);
    }
}
