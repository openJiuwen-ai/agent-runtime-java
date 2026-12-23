/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.codec;

import com.openjiuwen.service.protocol.rest.model.DecodedInput;
import com.openjiuwen.service.protocol.rest.model.InboundRequest;
import com.openjiuwen.service.protocol.rest.spi.RestRequestDecoder;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.Target;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;

/** Strict JSON decoder for messages. Deliberately does not copy arbitrary body fields into metadata. */
public final class DefaultRestRequestDecoder implements RestRequestDecoder {
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Override
    public DecodedInput decode(InboundRequest request) {
        JsonNode body;
        try {
            body = mapper.readTree(request.body());
        } catch (IOException failure) {
            throw new ProtocolDecodeException("invalid JSON", failure);
        }
        if (!body.isObject() || (body.has("stream") && !body.get("stream").isBoolean())) {
            throw new ProtocolDecodeException("invalid message");
        }
        boolean stream = body.path("stream").asBoolean(true);
        String session = required(body, "conversation_id");
        String id = optional(body, "message_id");
        if (body.has("edp.control")) {
            JsonNode command = body.get("edp.control");
            if (!command.isObject() || command.size() != 2 || id == null
                    || List.of("input", "query", "goal_id", "run_id", "operation_id", "interaction_id", "purpose")
                            .stream().anyMatch(body::has)) {
                throw new ProtocolDecodeException("invalid control");
            }
            ControlAction action = switch (required(command, "action")) {
                case "pause" -> ControlAction.PAUSE_GOAL;
                case "resume" -> ControlAction.RESUME_GOAL;
                case "cancel" -> ControlAction.CANCEL_GOAL;
                default -> throw new ProtocolDecodeException("unsupported control");
            };
            return new DecodedInput(session, id, stream, null, Target.goal(required(command, "goal_id")), null, action);
        }
        if (body.has("run_id")) {
            throw new ProtocolDecodeException("messages only address goals");
        }
        Target target = new Target(optional(body, "goal_id"), null, optional(body, "interaction_id"),
                optional(body, "operation_id"));
        return new DecodedInput(session, id, stream, required(body.path("input"), "query"), target,
                optional(body, "purpose"), null);
    }

    private static String optional(JsonNode parent, String name) {
        return parent.has(name) ? required(parent, name) : null;
    }

    private static String required(JsonNode parent, String name) {
        JsonNode field = parent.path(name);
        if (!field.isTextual() || field.textValue().isBlank()) {
            throw new ProtocolDecodeException("missing or invalid " + name);
        }
        return field.textValue();
    }
}
