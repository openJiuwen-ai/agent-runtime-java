/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.lifecycle.InterruptReason;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Covers the lifecycle interrupt hook: it forwards to the routing handler, which interrupts the thread that
 * runs the conversation, whatever the reason the SDK reports.
 *
 * @since 2026-12-19
 */
class LifecycleInterruptHandlerTest {

    @Test
    void interruptsTheThreadThatRunsTheConversation() throws Exception {
        RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> null);
        String conversationId = "c-1";
        CountDownLatch running = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread runner = new Thread(() -> {
            running.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException error) {
                interrupted.set(true);
            }
        });
        runner.start();
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        registerRunner(routing, conversationId, runner);

        new LifecycleInterruptHandler(routing).interrupt(conversationId, InterruptReason.LIFECYCLE_SHUTDOWN);

        runner.join(5_000);
        assertThat(interrupted).isTrue();
        assertThat(runner.isAlive()).isFalse();
    }

    @Test
    void everyReasonReachesTheAgent() throws Exception {
        for (InterruptReason reason : InterruptReason.values()) {
            RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> null);
            CountDownLatch running = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread runner = new Thread(() -> {
                running.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException error) {
                    interrupted.set(true);
                }
            });
            runner.start();
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            registerRunner(routing, "c", runner);

            new LifecycleInterruptHandler(routing).interrupt("c", reason);

            runner.join(5_000);
            assertThat(interrupted).as("reason %s", reason).isTrue();
        }
    }

    @Test
    void anIdleConversationIsLeftAlone() {
        RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> null);

        new LifecycleInterruptHandler(routing).interrupt("nobody", InterruptReason.LIFECYCLE_INTERRUPT);

        // nothing runs, so there is no thread to interrupt and nothing to assert beyond the absence of an error
    }

    /**
     * Puts a thread under a conversation the way {@code streamQuery} does. The routing handler keeps its runner
     * table private and only a real stream would populate it, so the test enters the table directly.
     *
     * @param routing the routing handler whose runner table is entered
     * @param conversationId the conversation to put the thread under
     * @param runner the thread to register
     * @throws Exception if the runner table of the routing handler cannot be accessed by reflection
     */
    @SuppressWarnings("unchecked")
    private static void registerRunner(RoutingAgentHandler routing, String conversationId, Thread runner)
            throws Exception {
        Field runners = RoutingAgentHandler.class.getDeclaredField("runners");
        runners.setAccessible(true);
        ((Map<String, Thread>) runners.get(routing)).put(conversationId, runner);
    }
}
