/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.codec;

import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.OutboundFrame;
import com.openjiuwen.service.protocol.rest.model.OutboundResponse;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.output.RestErrors;
import com.openjiuwen.service.protocol.rest.spi.RestResponseEncoder;
import com.openjiuwen.service.spec.engine.RuntimeError;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Default REST envelope for both JSON and SSE. */
public final class DefaultRestResponseEncoder implements RestResponseEncoder {
    @Override
    public OutboundResponse encodeResult(CallResult result) {
        RestEvent event = result.event();
        Map<String, Object> value = envelope(event);
        if (!result.recommendations().isEmpty()) {
            value.put("recommendations", result.recommendations());
        }
        int status = switch (event.name()) {
            case "pause_requested", "cancel_requested", "in_progress" -> 202;
            case "control_rejected" -> 409;
            default -> 200;
        };
        return OutboundResponse.of(status, value);
    }

    @Override
    public List<OutboundFrame> encodeEvent(RestEvent event) {
        return List.of(new OutboundFrame(event.name(), envelope(event)));
    }

    @Override
    public OutboundResponse encodeError(RuntimeError error) {
        return OutboundResponse.of(RestErrors.status(error), envelope(new RestEvent(
                new DisplayContext("", "", null, null, null), null, "error", error.message(),
                Map.of("code", error.code()))));
    }

    private static Map<String, Object> envelope(RestEvent event) {
        Map<String, Object> custom = new LinkedHashMap<>(event.fields());
        custom.put("event", event.name());
        if (!"result".equals(event.name()) && event.text() != null && !event.text().isEmpty()) {
            custom.put("content", event.text());
        }
        DisplayContext context = event.context();
        boolean success = !"error".equals(event.name()) && !"control_rejected".equals(event.name());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", success);
        body.put("agent_id", context.agentId());
        if (context.conversationId() != null) {
            body.put("conversation_id", context.conversationId());
        }
        if (context.goalId() != null) {
            body.put("goal_id", context.goalId());
        }
        if (context.runId() != null) {
            body.put("run_id", context.runId());
        }
        if (context.messageId() != null) {
            custom.put("message_id", context.messageId());
        }
        body.put("output", "result".equals(event.name()) ? event.text() : "");
        body.put("error", success ? "" : event.text());
        body.put("execution_time", "");
        body.put("custom_rsp_data", custom);
        return body;
    }
}
