/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.transport;

import com.openjiuwen.service.protocol.rest.codec.DefaultRestResponseEncoder;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.output.AnswerBuffer;
import com.openjiuwen.service.protocol.rest.output.RestErrors;
import com.openjiuwen.service.protocol.rest.spi.RestMessageCustomizer;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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

    void json(int status, RestEvent event, Map<String, Object> body, RestMessageCustomizer customizer) {
        write(status, MediaType.APPLICATION_JSON_VALUE, encode(event, body, customizer));
    }

    void frame(RestEvent event, boolean isObserving, RestMessageCustomizer customizer) {
        String cursor = isObserving && event.sequence() != null ? "id: " + event.sequence() + "\n" : "";
        String data = encode(event, DefaultRestResponseEncoder.envelope(event), customizer);
        write(HttpServletResponse.SC_OK, MediaType.TEXT_EVENT_STREAM_VALUE,
                "event: " + event.name() + "\n" + cursor + "data: " + data + "\n\n");
    }

    private static String encode(RestEvent event, Map<String, Object> body, RestMessageCustomizer customizer) {
        Object value = customizer == null || "error".equals(event.name()) ? body
                : customizer.onResponse(event.context(), JSON.valueToTree(body));
        if (value == null) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException invalid) {
            throw RestErrors.failure("UNCONFIRMED");
        }
    }

    private void write(int status, String type, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > AnswerBuffer.LIMIT) {
            throw RestErrors.failure("RESULT_LIMIT");
        }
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
}
