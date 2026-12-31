/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.util.Map;

/**
 * Delivery of A4P authorization events from the AgentServer to the Gateway.
 *
 * @since 2026-12-30
 */
@FunctionalInterface
public interface A4PPushPublisher {
    /**
     * Delivers one push message.
     *
     * @param message push message
     * @return whether at least one gateway accepted it
     */
    boolean publish(PushMessage message);

    /**
     * One A4P event push message, matching the Python {@code send_runtime_push} message shape.
     *
     * @param channelId target channel
     * @param sessionId session id
     * @param requestId A4P request id
     * @param agentRefMode authorizer route agent mode
     * @param agentRefId authorizer route agent id
     * @param appId application id
     * @param wsId websocket id hint
     * @param payload event payload carrying {@code event_type}
     */
    record PushMessage(String channelId, String sessionId, String requestId, String agentRefMode,
            String agentRefId, String appId, String wsId, Map<String, Object> payload) {
        public PushMessage {
            channelId = channelId == null || channelId.isBlank() ? "web" : channelId.strip();
            sessionId = sessionId == null ? "" : sessionId.strip();
            requestId = requestId == null ? "" : requestId.strip();
            agentRefMode = agentRefMode == null ? "" : agentRefMode.strip();
            agentRefId = agentRefId == null ? "" : agentRefId.strip();
            appId = appId == null ? "" : appId.strip();
            wsId = wsId == null ? "" : wsId.strip();
            payload = payload == null ? Map.of() : payload;
        }
    }
}
