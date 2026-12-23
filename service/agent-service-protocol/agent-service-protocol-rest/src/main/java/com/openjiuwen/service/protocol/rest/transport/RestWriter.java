/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.transport;

import com.openjiuwen.service.protocol.rest.model.OutboundFrame;
import com.openjiuwen.service.protocol.rest.model.OutboundResponse;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.output.AnswerBuffer;
import com.openjiuwen.service.protocol.rest.output.RestErrors;
import com.openjiuwen.service.protocol.rest.spi.RestResponseEncoder;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A single response writer owns all wire framing, including the resume cursor. */
final class RestWriter {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpServletResponse response;

    RestWriter(HttpServletResponse response) {
        this.response = response;
    }

    boolean committed() {
        return response.isCommitted();
    }

    void json(RestResponseEncoder encoder, OutboundResponse encoded, int status, RestEvent event) {
        if (encoded == null || encoded.status() != status || encoded.body() == null) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        try {
            JsonNode value = tree(encoded.body());
            validate(encoder, event, value, false, true);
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

    void frames(RestResponseEncoder encoder, RestEvent event, boolean observing) {
        List<OutboundFrame> frames = encoder.encodeEvent(event);
        if (frames == null || frames.isEmpty() || frames.size() > 64) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        try {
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
                validate(encoder, event, body, true, i == 0);
                wire.append("data: ").append(JSON.writeValueAsString(body)).append("\n\n");
                checkSize(wire.length());
            }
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

    /** Compare at the declared location, never by searching unrelated strings or frames. */
    private static void validate(RestResponseEncoder encoder, RestEvent event, JsonNode body, boolean streaming,
            boolean primary) {
        if (event == null) {
            return; // Framework-generated fallback error.
        }
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("/goal_id", event.context().goalId());
        expected.put("/run_id", event.context().runId());
        expected.put("/custom_rsp_data/message_id", event.context().messageId());
        expected.put("/custom_rsp_data/event", event.name());
        for (String key : List.of("interaction_id", "operation_id", "interrupt_id", "status", "code", "goals")) {
            expected.put("/custom_rsp_data/" + key, event.fields().get(key));
        }
        if ("task_input_required".equals(event.name()) || "goal_clarification".equals(event.name())) {
            expected.put("/custom_rsp_data/content", event.text());
        } else if ("result".equals(event.name())) {
            expected.put("/output", event.text());
        }
        expected.forEach((path, value) -> {
            String declared = encoder.fieldPath(path, streaming);
            JsonNode actual = body.at(declared);
            boolean required = primary && value != null;
            if ((required || !actual.isMissingNode()) && !actual.equals(JSON.valueToTree(value))
                    || !path.equals(declared) && !body.at(path).isMissingNode()) {
                throw RestErrors.failure("UNCONFIRMED");
            }
        });
    }
}
