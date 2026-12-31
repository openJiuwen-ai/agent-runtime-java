/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tests that the A4P User Authorizer RPCs route to {@link E2ARequestHandler#handleA4P}.
 *
 * @since 2026-12-30
 */
class A4PDispatchTest {
    @Test
    void dispatch_a4pMethods_routeToHandleA4P() {
        for (String method : E2AConstants.A4P_METHODS) {
            List<String> seen = new ArrayList<>();
            E2ADispatcher dispatcher = new E2ADispatcher(new RecordingHandler(seen), null);
            CapturingChannel channel = new CapturingChannel();
            dispatcher.dispatch(new E2ARequestContext(method, Map.of("session_id", "s1"), "s1", "r1", "u1",
                    "web", false, Map.of()), channel, "conn-1");
            assertThat(seen).containsExactly(method);
            assertThat(channel.responses).hasSize(1);
            assertThat(channel.responses.get(0).body()).containsEntry(E2AResponse.BODY_RESULT,
                    Map.of("method", method));
        }
    }

    @Test
    void dispatch_defaultHandler_answersMethodNotFound() {
        E2ADispatcher dispatcher = new E2ADispatcher(new MinimalHandler(), null);
        CapturingChannel channel = new CapturingChannel();
        dispatcher.dispatch(new E2ARequestContext("a4p.authorization.pending", Map.of(), "s1", "r1", "u1",
                "web", false, Map.of()), channel, "conn-1");
        assertThat(channel.responses).hasSize(1);
        assertThat(channel.responses.get(0).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = channel.responses.get(0).body();
        assertThat(body).containsKey("details");
    }

    private static final class RecordingHandler extends MinimalHandler {
        private final List<String> seen;

        private RecordingHandler(List<String> seen) {
            this.seen = seen;
        }

        @Override
        public HandlerResult handleA4P(E2ARequestContext request) {
            seen.add(request.method());
            return HandlerResult.ok(Map.of("method", request.method()));
        }
    }

    private static class MinimalHandler implements E2ARequestHandler {
        @Override
        public HandlerResult createSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult listSessions(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult getSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult renameSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult deleteSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public void history(E2ARequestContext request, ResponseChannel channel) {
        }

        @Override
        public void chat(E2ARequestContext request, ResponseChannel channel) {
        }

        @Override
        public HandlerResult interrupt(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }
    }

    private static final class CapturingChannel implements ResponseChannel {
        private final List<E2AResponse> responses = new ArrayList<>();
        private boolean isClosed;

        @Override
        public void send(E2AResponse response) {
            if (!isClosed) {
                responses.add(response);
            }
        }

        @Override
        public void close() {
            isClosed = true;
        }
    }
}
