/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPushPublisher;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Delivers A4P authorization events to the Gateway over the E2A server push channel.
 *
 * @since 2026-12-30
 */
public final class A4PEventPublisher implements A4PPushPublisher {
    private final E2AServerPush serverPush;

    /**
     * Creates the publisher.
     *
     * @param serverPush server push registry, may be null when the push ingress is off
     */
    public A4PEventPublisher(E2AServerPush serverPush) {
        this.serverPush = serverPush;
    }

    @Override
    public boolean publish(PushMessage message) {
        if (serverPush == null || message == null || !serverPush.isConnected()) {
            return false;
        }
        Map<String, Object> payload = new LinkedHashMap<>(message.payload());
        E2AResponse frame = E2AResponse.complete(message.requestId(), payload, message.channelId());
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (!message.appId().isEmpty()) {
            metadata.put("app_id", message.appId());
        }
        if (!message.wsId().isEmpty()) {
            metadata.put("ws_id", message.wsId());
        }
        Map<String, Object> agentRef = new LinkedHashMap<>();
        agentRef.put("mode", message.agentRefMode());
        agentRef.put("id", message.agentRefId());
        return serverPush.push(frame, message.sessionId(), metadata, agentRef) > 0;
    }
}
