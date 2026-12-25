/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests that scheduled-task methods reach the handler extension hook on the
 * shared E2A dispatcher path.
 *
 * @since 2026-12-22
 */
class ScheduledMethodDispatchTest {
    @Test
    void dispatch_cronAndHeartbeatMethods_routeToHandleScheduled() {
        AtomicReference<String> seen = new AtomicReference<>();
        E2ADispatcher dispatcher = new E2ADispatcher(new RecordingHandler(seen), null);
        CapturingChannel channel = new CapturingChannel();
        dispatcher.dispatch(new E2ARequestContext("cron.job.meta", Map.of(), null, "r1", "u1", "web",
                false, Map.of()), channel, "conn-1");
        assertThat(seen.get()).isEqualTo("cron.job.meta");
        assertThat(channel.responses).hasSize(1);

        CapturingChannel heartbeatChannel = new CapturingChannel();
        dispatcher.dispatch(new E2ARequestContext("heartbeat.job.list", Map.of(), "sess-1", "r2", "u1", "web",
                false, Map.of()), heartbeatChannel, "conn-1");
        assertThat(seen.get()).isEqualTo("heartbeat.job.list");
        assertThat(heartbeatChannel.responses).hasSize(1);

        CapturingChannel actionChannel = new CapturingChannel();
        dispatcher.dispatch(new E2ARequestContext("heartbeat.job", Map.of(), "sess-1", "r3", "u1", "web",
                false, Map.of()), actionChannel, "conn-1");
        assertThat(seen.get()).isEqualTo("heartbeat.job");
        assertThat(actionChannel.responses).hasSize(1);
    }

    private static final class RecordingHandler implements E2ARequestHandler {
        private final AtomicReference<String> seen;

        RecordingHandler(AtomicReference<String> seen) {
            this.seen = seen;
        }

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

        @Override
        public HandlerResult handleScheduled(E2ARequestContext request) {
            seen.set(request.method());
            return HandlerResult.ok(Map.of("method", request.method()));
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
