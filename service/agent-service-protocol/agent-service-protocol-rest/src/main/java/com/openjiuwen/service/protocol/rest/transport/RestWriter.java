/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.transport;

import com.openjiuwen.service.protocol.rest.model.OutboundFrame;
import com.openjiuwen.service.protocol.rest.model.OutboundResponse;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.output.AnswerBuffer;
import com.openjiuwen.service.protocol.rest.output.RestErrors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** A single response writer owns all wire framing, including the resume cursor. */
final class RestWriter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpServletResponse response;

    RestWriter(HttpServletResponse response) {
        this.response = response;
    }

    boolean committed() {
        return response.isCommitted();
    }

    void json(OutboundResponse encoded, int status, RestEvent event) {
        if (encoded == null || encoded.status() != status || encoded.body() == null) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        try {
            JsonNode value = tree(encoded.body());
            validate(event, value);
            byte[] body = JSON.writeValueAsBytes(value);
            checkSize(body.length);
            String contentType = MediaType.APPLICATION_JSON_VALUE;
            for (Map.Entry<String, String> header : encoded.headers().entrySet()) {
                if (header.getKey().equalsIgnoreCase("Content-Type")) {
                    MediaType type = MediaType.parseMediaType(header.getValue());
                    if (!type.isConcrete() || !"application".equals(type.getType())
                            || !("json".equals(type.getSubtype()) || type.getSubtype().endsWith("+json"))) {
                        throw RestErrors.failure("UNCONFIRMED");
                    }
                    contentType = type.toString();
                } else if (header.getKey().equalsIgnoreCase("Retry-After") && header.getValue().matches("[0-9]+")) {
                    response.setHeader("Retry-After", header.getValue());
                }
            }
            response.setStatus(status);
            response.setContentType(contentType);
            response.setHeader("Cache-Control", "no-store");
            response.getOutputStream().write(body);
            response.flushBuffer();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    void frames(List<OutboundFrame> frames, RestEvent event, boolean observing) {
        if (frames == null || frames.isEmpty() || frames.size() > 64) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        try {
            var data = JSON.createArrayNode();
            StringBuilder wire = new StringBuilder();
            for (int i = 0; i < frames.size(); i++) {
                OutboundFrame frame = frames.get(i);
                if (frame.eventName() != null) {
                    if (!frame.eventName().matches("[A-Za-z0-9_.-]{1,100}")) {
                        throw RestErrors.failure("UNCONFIRMED");
                    }
                    wire.append("event: ").append(frame.eventName()).append('\n');
                }
                if (observing && i == frames.size() - 1 && event.sequence() != null) {
                    wire.append("id: ").append(event.sequence()).append('\n');
                }
                JsonNode body = tree(frame.data());
                data.add(body);
                wire.append("data: ").append(JSON.writeValueAsString(body)).append("\n\n");
                checkSize(wire.length());
            }
            validate(event, data);
            byte[] bytes = wire.toString().getBytes(StandardCharsets.UTF_8);
            checkSize(bytes.length);
            if (!committed()) {
                response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setHeader("Cache-Control", "no-store");
            }
            response.getOutputStream().write(bytes);
            response.flushBuffer();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static JsonNode tree(Object value) {
        if (value == null) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        if (value instanceof String json) {
            try {
                JsonNode parsed = JSON.readTree(json);
                if (parsed == null || parsed.isMissingNode()) {
                    throw RestErrors.failure("UNCONFIRMED");
                }
                return parsed;
            } catch (IOException invalid) {
                throw RestErrors.failure("UNCONFIRMED");
            }
        }
        return JSON.valueToTree(value);
    }

    private static void checkSize(int size) {
        if (size > AnswerBuffer.LIMIT) {
            throw RestErrors.failure("RESULT_LIMIT");
        }
    }

    /** Enterprise encoders can rename fields, but must preserve the protected values. */
    private static void validate(RestEvent event, JsonNode body) {
        if (event == null) {
            return;
        }
        require(body, event.context().goalId());
        for (String key : List.of("interaction_id", "operation_id", "interrupt_id", "status", "code")) {
            require(body, event.fields().get(key));
        }
        switch (event.name()) {
            case "pause_requested", "cancel_requested", "control_rejected" -> require(body, event.context().messageId());
            case "task_input_required", "goal_clarification", "result" -> require(body, event.text());
            default -> {
                // Other display fields may be changed by the encoder.
            }
        }
    }

    private static void require(JsonNode body, Object expected) {
        if (expected != null && !expected.toString().isEmpty() && !contains(body, expected.toString())) {
            throw RestErrors.failure("UNCONFIRMED");
        }
    }

    private static boolean contains(JsonNode node, String value) {
        if (node.isTextual()) {
            return node.textValue().equals(value);
        }
        for (JsonNode child : node) {
            if (contains(child, value)) {
                return true;
            }
        }
        return false;
    }
}
