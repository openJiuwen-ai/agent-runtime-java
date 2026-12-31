/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.codec;

import com.openjiuwen.service.protocol.rest.model.DecodedInput;
import com.openjiuwen.service.protocol.rest.model.InboundRequest;
import com.openjiuwen.service.protocol.rest.spi.RestMessageCustomizer;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.Target;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Strict JSON decoder for messages. Deliberately does not copy arbitrary body fields into metadata.
 *
 * @since 0.1.6
 */
public final class DefaultRestRequestDecoder {
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * Validates and decodes a REST request after optional customization.
     *
     * @param request inbound request with the original body
     * @param customizer optional hook for adapting the request body
     * @return validated input for the engine
     */
    public DecodedInput decode(InboundRequest request, RestMessageCustomizer customizer) {
        JsonNode body;
        try {
            body = mapper.readTree(request.body());
        } catch (IOException failure) {
            throw new ProtocolDecodeException("invalid JSON", failure);
        }
        if (!(body instanceof ObjectNode object)) {
            throw new ProtocolDecodeException("expected JSON object");
        }
        Map<String, String> fields = customizer == null ? Map.of() : new HashMap<>();
        if (customizer != null) {
            body = customizer.onRequest(request, object, fields);
        }
        if (body == null || body.has("stream") && !body.get("stream").isBoolean()) {
            throw new ProtocolDecodeException("invalid message");
        }
        boolean isStream = body.path("stream").asBoolean(true);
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
            return new DecodedInput(session, id, isStream, null, Target.goal(required(command, "goal_id")), null,
                    action, fields);
        }
        if (body.has("run_id")) {
            throw new ProtocolDecodeException("messages only address goals");
        }
        Target target = new Target(optional(body, "goal_id"), null, optional(body, "interaction_id"),
                optional(body, "operation_id"));
        return new DecodedInput(session, id, isStream, required(body.path("input"), "query"), target,
                optional(body, "purpose"), null, fields);
    }

    private static String optional(JsonNode parent, String name) {
        return textField(parent, name).orElse(null);
    }

    private static String required(JsonNode parent, String name) {
        return textField(parent, name).orElseThrow(() -> new ProtocolDecodeException("missing or invalid " + name));
    }

    private static Optional<String> textField(JsonNode parent, String name) {
        JsonNode field = parent.get(name);
        if (field == null) {
            return Optional.empty();
        }
        if (!field.isTextual() || field.textValue().isBlank()) {
            throw new ProtocolDecodeException("missing or invalid " + name);
        }
        return Optional.of(field.textValue());
    }
}
