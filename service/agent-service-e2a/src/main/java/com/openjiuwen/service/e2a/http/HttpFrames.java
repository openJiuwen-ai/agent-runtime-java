/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Encodes response frames in the shapes the gateway reads over HTTP.
 *
 * <p>HTTP uses its own envelope, not the WebSocket frame: a streamed frame becomes a six-field SSE record whose
 * {@code payload} is the event, and a unary answer becomes a body with {@code ok} and either {@code data} or
 * {@code error}. A business failure is reported with status 200 and {@code ok=false}; only an unreadable body
 * and an unknown path use another status, because the gateway treats 4xx and 5xx as a pod failure and replaces
 * the pod.
 *
 * @since 2026-12-18
 */
final class HttpFrames {

    /** Text of the keepalive comment line, without the SSE comment prefix. */
    static final String KEEPALIVE_COMMENT = "keepalive";

    private HttpFrames() {
    }

    /**
     * Encode the first frame of the push subscription.
     *
     * @return the handshake frame
     */
    static String pushReady() {
        return dataLine(Map.of("event_type", "gateway.push_ready"));
    }

    /**
     * Encode one response frame as the JSON of an SSE record.
     *
     * @param response the frame
     * @return the record as a single line of JSON
     */
    static String sseData(E2AResponse response) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("request_id", response.requestId());
        record.put("channel_id", response.channel());
        record.put("payload", payload(response));
        record.put("is_complete", response.finalFrame());
        record.put("metadata", Map.of());
        record.put("sequence", response.sequence());
        return E2AJson.write(record);
    }

    /**
     * Encode one response frame as an SSE record.
     *
     * @param response the frame
     * @return the record text, ending with an empty line
     */
    static String sse(E2AResponse response) {
        return "data: " + sseData(response) + "\n\n";
    }

    /**
     * Body of a successful unary answer.
     *
     * @param response the terminal success frame
     * @return the body
     */
    static Map<String, Object> ok(E2AResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", response.requestId());
        body.put("ok", true);
        body.put("data", response.body().get(E2AResponse.BODY_RESULT));
        body.put("metadata", Map.of());
        return body;
    }

    /**
     * Body of a failed unary answer.
     *
     * @param response the terminal error frame
     * @return the body
     */
    static Map<String, Object> failure(E2AResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", response.requestId());
        body.put("ok", false);
        body.put("error", response.body());
        body.put("metadata", Map.of());
        return body;
    }

    /**
     * Body of a failure that has no response frame, such as an unknown path.
     *
     * @param code business code
     * @param message human readable text
     * @return the body
     */
    static Map<String, Object> failure(String code, String message) {
        return failure(E2AResponse.error(null, code, message, null));
    }

    /**
     * Build the body of an unreadable request.
     *
     * @param message description of the problem
     * @return the body
     */
    static Map<String, Object> invalidJson(String message) {
        return failure(E2AResponse.error(null, E2AConstants.CODE_INVALID_JSON, message, null));
    }

    private static Object payload(E2AResponse response) {
        Map<String, Object> body = response.body();
        if (body.containsKey(E2AResponse.BODY_RESULT)) {
            return body.get(E2AResponse.BODY_RESULT);
        }
        if (body.containsKey(E2AResponse.BODY_DELTA)) {
            return body.get(E2AResponse.BODY_DELTA);
        }
        return body.get(E2AResponse.BODY_DETAILS) == null ? body : body.get(E2AResponse.BODY_DETAILS);
    }

    private static String dataLine(Map<String, Object> record) {
        return "data: " + E2AJson.write(record) + "\n\n";
    }
}
