/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import org.junit.jupiter.api.Test;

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

    private static HistoryAwareCoreAgentHandler handler(ExternalSvcAdapterRegistrar registrar, String agentId) {
        return new HistoryAwareCoreAgentHandler(mock(DeepAgent.class), registrar);
    }
}
