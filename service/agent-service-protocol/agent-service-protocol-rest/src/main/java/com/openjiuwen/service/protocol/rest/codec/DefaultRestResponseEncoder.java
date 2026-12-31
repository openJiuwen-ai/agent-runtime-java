/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.codec;

import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.RestEvent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Default REST envelope for both JSON and SSE.
 *
 * @since 0.1.6
 */
public final class DefaultRestResponseEncoder {
    private DefaultRestResponseEncoder() {
    }

    /**
     * Encodes the accumulated result for a non-streaming call.
     *
     * @param result accumulated non-streaming reply
     * @return JSON fields for the completed response
     */
    public static Map<String, Object> encodeResult(CallResult result) {
        RestEvent event = result.event();
        Map<String, Object> value = envelope(event);
        if (!result.recommendations().isEmpty()) {
            value.put("recommendations", result.recommendations());
        }
        return value;
    }

    /**
     * Builds the public response envelope for one event.
     *
     * @param event event to process
     * @return fields of the event envelope
     */
    public static Map<String, Object> envelope(RestEvent event) {
        Map<String, Object> custom = new LinkedHashMap<>(event.fields());
        custom.put("event", event.name());
        if (!"result".equals(event.name()) && event.text() != null && !event.text().isEmpty()) {
            custom.put("content", event.text());
        }
        DisplayContext context = event.context();
        boolean isSuccess = !"error".equals(event.name()) && !"control_rejected".equals(event.name());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", isSuccess);
        body.put("agent_id", context.agentId());
        put(body, "conversation_id", context.conversationId());
        put(body, "goal_id", context.goalId());
        put(body, "run_id", context.runId());
        put(custom, "message_id", context.messageId());
        body.put("output", "result".equals(event.name()) ? event.text() : "");
        body.put("error", isSuccess ? "" : event.text());
        body.put("execution_time", "");
        body.put("custom_rsp_data", custom);
        return body;
    }

    private static void put(Map<String, Object> fields, String key, String value) {
        if (value != null) {
            fields.put(key, value);
        }
    }
}
