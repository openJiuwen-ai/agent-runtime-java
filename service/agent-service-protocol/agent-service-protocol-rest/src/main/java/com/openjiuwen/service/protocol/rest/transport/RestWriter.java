/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.transport;

import com.openjiuwen.service.protocol.rest.codec.DefaultRestResponseEncoder;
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
        String type = MediaType.APPLICATION_JSON_VALUE;
        for (var header : encoded.headers().entrySet()) {
            if ("Content-Type".equalsIgnoreCase(header.getKey())) {
                MediaType media = MediaType.parseMediaType(header.getValue());
                if (!media.isConcrete() || !"application".equals(media.getType())
                        || !("json".equals(media.getSubtype()) || media.getSubtype().endsWith("+json"))) {
                    throw RestErrors.failure("UNCONFIRMED");
                }
                type = media.toString();
            } else if ("Retry-After".equalsIgnoreCase(header.getKey()) && header.getValue().matches("[0-9]+")) {
                response.setHeader("Retry-After", header.getValue());
            }
        }
        write(status, type, encode(encoder, event, encoded.body(), false, true));
    }

    void frames(RestResponseEncoder encoder, RestEvent event, boolean observing) {
        List<OutboundFrame> frames = encoder.encodeEvent(event);
        if (frames == null || frames.isEmpty() || frames.size() > 64) {
            throw RestErrors.failure("UNCONFIRMED");
        }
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
            wire.append("data: ").append(encode(encoder, event, frame.data(), true, i == 0)).append("\n\n");
            checkSize(wire.length());
        }
        write(HttpServletResponse.SC_OK, MediaType.TEXT_EVENT_STREAM_VALUE, wire.toString());
    }

    private void write(int status, String type, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        checkSize(bytes.length);
        if (!committed()) {
            response.setStatus(status);
            response.setContentType(type);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Cache-Control", "no-store");
        }
        try {
            response.getOutputStream().write(bytes);
            response.flushBuffer();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void checkSize(int size) {
        if (size > AnswerBuffer.LIMIT) {
            throw RestErrors.failure("RESULT_LIMIT");
        }
    }

    private static String encode(RestResponseEncoder encoder, RestEvent event, Object value, boolean stream,
            boolean primary) {
        try {
            if (encoder instanceof DefaultRestResponseEncoder || event == null) {
                return JSON.writeValueAsString(value);
            }
            JsonNode body = value instanceof String json ? JSON.readTree(json) : JSON.valueToTree(value);
            if (body == null || body.isMissingNode() || body.isNull()) {
                throw RestErrors.failure("UNCONFIRMED");
            }
            validate(encoder, event, body, stream, primary);
            return JSON.writeValueAsString(body);
        } catch (IOException invalid) {
            throw RestErrors.failure("UNCONFIRMED");
        }
    }

    /** Compare at the declared location, never by searching unrelated strings or frames. */
    private static void validate(RestResponseEncoder encoder, RestEvent event, JsonNode body, boolean streaming,
            boolean primary) {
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
