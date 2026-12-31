/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPushPublisher;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests of the E2A server push wire emitted for A4P authorization events.
 *
 * @since 2026-12-30
 */
class A4PEventPublisherTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void publish_emitsServerPushWireWithRoutingMetadata() throws Exception {
        E2AServerPush serverPush = new E2AServerPush();
        AtomicReference<String> wire = new AtomicReference<>();
        serverPush.register("gateway-1", wire::set);
        A4PEventPublisher publisher = new A4PEventPublisher(serverPush);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "a4p.authorization_request");
        payload.put("requestId", "mdt_1");
        boolean isDelivered = publisher.publish(new A4PPushPublisher.PushMessage("web", "s1", "mdt_1", "agent",
                "default", "app1", "ws1", payload));

        assertThat(isDelivered).isTrue();
        Map<String, Object> decoded = MAPPER.readValue(wire.get(), new TypeReference<Map<String, Object>>() { });
        assertThat(decoded).containsEntry("session_id", "s1");
        assertThat(decoded).containsEntry("request_id", "mdt_1");
        assertThat(decoded).containsEntry("agent_ref", Map.of("mode", "agent", "id", "default"));
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) decoded.get("metadata");
        assertThat(metadata).containsEntry("_jiuwenswarm_server_push", true)
                .containsEntry("app_id", "app1").containsEntry("ws_id", "ws1");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) decoded.get("body");
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) body.get("result");
        assertThat(result).containsEntry("event_type", "a4p.authorization_request")
                .containsEntry("requestId", "mdt_1");
    }

    @Test
    void publish_withoutConnectedGateway_answersFalse() {
        A4PEventPublisher publisher = new A4PEventPublisher(new E2AServerPush());
        assertThat(publisher.publish(new A4PPushPublisher.PushMessage("web", "s1", "r1", "agent", "default",
                "app1", "", Map.of("event_type", "a4p.authorization_request")))).isFalse();
        assertThat(new A4PEventPublisher(null).publish(new A4PPushPublisher.PushMessage("web", "s1", "r1",
                "agent", "default", "app1", "", Map.of()))).isFalse();
    }
}
