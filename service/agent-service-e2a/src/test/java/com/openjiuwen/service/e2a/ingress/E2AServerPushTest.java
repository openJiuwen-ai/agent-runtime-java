/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link E2AServerPush}.
 *
 * @since 2026-12-23
 */
class E2AServerPushTest {

    @Test
    void push_marksTheFrameTheWayTheGatewayRecognizesIt() {
        E2AServerPush push = new E2AServerPush();
        List<String> sent = new ArrayList<>();
        push.register("conn-1", sent::add);
        push.register("conn-2", frame -> {
            throw new IllegalStateException("connection closed");
        });

        int delivered = push.push(E2AResponse.complete("req-1",
                Map.of("event_type", "chat.final", "content", "done"), "web"), "session-1",
                Map.of("cron_session_stream", true));

        assertThat(delivered).isEqualTo(1);
        Map<String, Object> wire = E2AJson.readMap(sent.get(0));
        assertThat(wire).containsEntry("session_id", "session-1").containsEntry("response_kind", "e2a.complete");
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) wire.get("metadata");
        assertThat(metadata).containsEntry(E2AServerPush.SERVER_PUSH_METADATA_KEY, true)
                .containsEntry("cron_session_stream", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) wire.get("body");
        assertThat(body.get("result")).isEqualTo(Map.of("event_type", "chat.final", "content", "done"));
    }

    @Test
    void pushWithoutSessionAndMetadata_leavesBothOut() {
        E2AServerPush push = new E2AServerPush();
        List<String> sent = new ArrayList<>();
        push.register("conn-1", sent::add);

        push.push(E2AResponse.complete("req-2", Map.of("event_type", "cron.run.updated"), "web"), null, null);

        Map<String, Object> wire = E2AJson.readMap(sent.get(0));
        assertThat(wire).doesNotContainKey("session_id");
        assertThat(wire.get("metadata")).isEqualTo(Map.of(E2AServerPush.SERVER_PUSH_METADATA_KEY, true));
    }

    @Test
    void unregister_removesTheConnection() {
        E2AServerPush push = new E2AServerPush();
        List<String> sent = new ArrayList<>();
        push.register("conn-1", sent::add);
        assertThat(push.isConnected()).isTrue();
        assertThat(push.connectionCount()).isEqualTo(1);

        push.unregister("conn-1");

        assertThat(push.isConnected()).isFalse();
        assertThat(push.push(E2AResponse.complete("req-3", Map.of(), "web"), null, null)).isZero();
        assertThat(sent).isEmpty();
    }
}
