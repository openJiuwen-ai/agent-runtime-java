/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.FamilyHandler;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.http.E2AExtensionHttpController;
import com.openjiuwen.service.e2a.http.E2AHttpConfiguration;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests that the application context wires the executor of slow calls and stops it.
 *
 * @since 2026-12-23
 */
class E2ADispatchConfigurationTest {

    private final FamilyHandler handler = new FamilyHandler();

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(E2ADispatchConfiguration.class, E2AHttpConfiguration.class))
            .withBean(E2ARequestHandler.class, () -> handler);

    @Test
    void context_slowCall_runsOnANamedThreadOfItsOwnPool() {
        AtomicReference<ExecutorService> pool = new AtomicReference<>();
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(E2AExtensionHttpController.class);
            pool.set(context.getBean("e2aSlowCallExecutor", ExecutorService.class));
            CountDownLatch closed = new CountDownLatch(1);

            context.getBean(E2ADispatcher.class).dispatch(new E2ARequestContext("mcp.connect", Map.of(), null, "r1",
                    "u1", "web", false, Map.of()), new ResponseChannel() {
                        @Override
                        public void send(E2AResponse response) {
                            // Only the thread that ran the call matters here.
                        }

                        @Override
                        public void close() {
                            closed.countDown();
                        }
                    }, "c1");

            assertThat(closed.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(handler.last().thread()).startsWith("e2a-slow-");
        });
        assertThat(pool.get().isShutdown()).as("the pool stops with the context").isTrue();
    }
}
