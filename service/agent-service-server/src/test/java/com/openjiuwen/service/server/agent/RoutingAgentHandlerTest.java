/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Covers the lifecycle contract of the routing handler: one agent per prepared request, released exactly once
 * when the task completes, and never reachable from another conversation.
 *
 * @since 2026-12-18
 */
class RoutingAgentHandlerTest {
    private static final String CONVERSATION = "session-1";

    private final List<RecordingHandler> built = new ArrayList<>();
    private final RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> {
        RecordingHandler handler = new RecordingHandler();
        built.add(handler);
        return handler;
    });

    @Test
    void releasesTheAgentWhenTheTaskCompletes() {
        routing.bind(profile(), CONVERSATION);
        Optional<Object> token = routing.prepareTask(request(CONVERSATION));
        routing.streamQuery(request(CONVERSATION), observer());
        routing.completeTask(token);

        assertThat(built).hasSize(1);
        assertThat(built.get(0).streamed.get()).isEqualTo(1);
        assertThat(built.get(0).stopped.get()).isEqualTo(1);
    }

    @Test
    void releasesTheAgentWhenTheRequestFails() {
        RecordingHandler failing = new RecordingHandler();
        failing.failure = new IllegalStateException("model unavailable");
        RoutingAgentHandler handler = new RoutingAgentHandler((profile, request) -> failing);
        handler.bind(profile(), CONVERSATION);
        Optional<Object> token = handler.prepareTask(request(CONVERSATION));

        assertThatThrownBy(() -> handler.streamQuery(request(CONVERSATION), observer()))
            .isInstanceOf(IllegalStateException.class);
        handler.completeTask(token);

        assertThat(failing.stopped.get()).isEqualTo(1);
    }

    @Test
    void refusesASecondRequestOnTheSameConversation() {
        routing.bind(profile(), CONVERSATION);
        Optional<Object> first = routing.prepareTask(request(CONVERSATION));
        routing.bind(profile(), CONVERSATION);

        assertThatThrownBy(() -> routing.prepareTask(request(CONVERSATION)))
            .isInstanceOf(IllegalStateException.class);
        // the agent built for the refused request is released, the first one stays in service
        assertThat(built).hasSize(2);
        assertThat(built.get(1).stopped.get()).isEqualTo(1);
        assertThat(built.get(0).stopped.get()).isEqualTo(0);

        routing.completeTask(first);
        assertThat(built.get(0).stopped.get()).isEqualTo(1);
    }

    @Test
    void refusesARequestWhoseModelWasNotBound() {
        assertThatThrownBy(() -> routing.prepareTask(request(CONVERSATION)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(built).isEmpty();
    }

    @Test
    void aBindingIsSingleUse() {
        routing.bind(profile(), CONVERSATION);
        routing.prepareTask(request(CONVERSATION));
        routing.completeTask(Optional.of(CONVERSATION));

        assertThatThrownBy(() -> routing.prepareTask(request(CONVERSATION)))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ignoresAForeignOrEmptyToken() {
        routing.bind(profile(), CONVERSATION);
        routing.prepareTask(request(CONVERSATION));

        routing.completeTask(Optional.empty());
        routing.completeTask(Optional.of("another-conversation"));

        assertThat(built.get(0).stopped.get()).isEqualTo(0);
    }

    @Test
    void requiresTheConversationId() {
        assertThatThrownBy(() -> routing.prepareTask(request(" ")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void interruptsTheThreadThatRunsTheConversation() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        RecordingHandler blocking = new RecordingHandler();
        blocking.onStream = () -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException error) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
        };
        RoutingAgentHandler handler = new RoutingAgentHandler((profile, request) -> blocking);
        handler.bind(profile(), CONVERSATION);
        Optional<Object> token = handler.prepareTask(request(CONVERSATION));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                handler.streamQuery(request(CONVERSATION), observer());
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        runner.start();

        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(handler.interrupt(CONVERSATION)).isTrue();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        runner.join(5000);

        assertThat(failure.get()).isNull();
        handler.completeTask(token);
        assertThat(blocking.stopped.get()).isEqualTo(1);
    }

    @Test
    void interruptReportsFalseWhenNothingRuns() {
        assertThat(routing.interrupt("another-conversation")).isFalse();

        routing.bind(profile(), CONVERSATION);
        routing.prepareTask(request(CONVERSATION));
        // prepared but not streaming yet: there is no thread to interrupt
        assertThat(routing.interrupt(CONVERSATION)).isFalse();
    }

    @Test
    void theRunnerIsForgottenOnceTheStreamEnds() {
        RecordingHandler handler = new RecordingHandler();
        RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> handler);
        routing.bind(profile(), CONVERSATION);
        Optional<Object> token = routing.prepareTask(request(CONVERSATION));
        routing.streamQuery(request(CONVERSATION), observer());

        assertThat(routing.interrupt(CONVERSATION)).isFalse();

        routing.completeTask(token);
        assertThat(handler.stopped.get()).isEqualTo(1);
    }

    private static ModelProfile profile() {
        return new ModelProfile("model", "https://example.invalid", "key", "OpenAI", 0.0, 0.0, null, true,
            "model", null, true, 0);
    }

    private static ServeRequest request(String conversationId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(conversationId);
        return request;
    }

    private static QueryStreamObserver observer() {
        return new QueryStreamObserver() {
            @Override
            public void onNext(com.openjiuwen.service.spec.dto.QueryChunk chunk) {
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    /** Records how often the lifecycle and forwarding methods were called. */
    private static final class RecordingHandler implements AgentHandler {
        private final AtomicInteger streamed = new AtomicInteger();
        private final AtomicInteger stopped = new AtomicInteger();
        private volatile Runnable onStream;
        private volatile RuntimeException failure;

        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            streamed.incrementAndGet();
            Runnable hook = onStream;
            if (hook != null) {
                hook.run();
            }
            if (failure != null) {
                throw failure;
            }
            observer.onComplete();
        }

        @Override
        public void stop() {
            stopped.incrementAndGet();
        }
    }
}
