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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies that the handler of a pooled agent forwards everything and gives the agent back exactly once
 * instead of stopping it.
 */
class PooledAgentHandlerTest {

    @Test
    void stoppingHandsTheAgentBackOnceAndNeverStopsIt() {
        Recording agent = new Recording();
        AtomicInteger handBacks = new AtomicInteger();
        PooledAgentHandler handler = new PooledAgentHandler(agent, handBacks::incrementAndGet);

        handler.stop();
        handler.stop();

        assertThat(handBacks).hasValue(1);
        assertThat(agent.isStopped).isFalse();
    }

    @Test
    void everyCallReachesTheAgent() {
        Recording agent = new Recording();
        PooledAgentHandler handler = new PooledAgentHandler(agent, () -> { });
        ServeRequest request = new ServeRequest();

        handler.prepareTask(request);
        handler.completeTask(Optional.of("token"));
        handler.query(request);
        handler.clearSession("conversation");

        assertThat(agent.calls).containsExactly("prepareTask", "completeTask", "query", "clearSession");
        assertThat(handler.supportsSessionOperations()).isTrue();
    }

    @Test
    void aFailingCallFailsTheCaller() {
        PooledAgentHandler handler = new PooledAgentHandler(new Recording(), () -> {
            throw new IllegalStateException("pool is closed");
        });

        assertThatThrownBy(handler::stop).isInstanceOf(IllegalStateException.class)
                .hasMessage("pool is closed");
    }

    private static final class Recording implements AgentHandler {
        private final List<String> calls = new ArrayList<>();
        private boolean isStopped;

        @Override
        public Optional<Object> prepareTask(ServeRequest request) {
            calls.add("prepareTask");
            return Optional.empty();
        }

        @Override
        public void completeTask(Optional<Object> taskToken) {
            calls.add("completeTask");
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            calls.add("query");
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            calls.add("streamQuery");
        }

        @Override
        public void clearSession(String conversationId) {
            calls.add("clearSession");
        }

        @Override
        public boolean supportsSessionOperations() {
            return true;
        }

        @Override
        public void stop() {
            isStopped = true;
        }
    }
}
