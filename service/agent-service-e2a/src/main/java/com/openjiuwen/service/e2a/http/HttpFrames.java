/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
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
     * Encode the first frame of the push subscription: the JSON record alone. Spring's {@code SseEmitter}
     * writes the {@code data:} prefix, so the record must not carry one, or the line would read
     * {@code data:data: ...} and a standard SSE parser would hand the gateway the literal {@code data: ...}.
     *
     * @return the handshake frame as JSON
     */
    static String pushReady() {
        return E2AJson.write(Map.of("event_type", "gateway.push_ready"));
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
        record.put("is_complete", response.isFinalFrame());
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
     * <p>The E2A frame carries the business code in {@code details.code} under a fixed outer {@code code}, but
     * the gateway's HTTP client reads {@code error.code} first and only falls back to {@code details.code} when
     * the former is empty. Left as it is, every business failure would reach the gateway as the outer code and
     * a missing session could not be told from an internal error. So the HTTP body promotes the business code
     * to {@code error.code} and keeps the frame's body as {@code details} for clients that read it.
     *
     * @param response the terminal error frame
     * @return the body
     */
    static Map<String, Object> failure(E2AResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", response.requestId());
        body.put("ok", false);
        body.put("error", errorOf(response.body()));
        body.put("metadata", Map.of());
        return body;
    }

    /**
     * Shape of the {@code error} object: the business code on top, the frame body kept as details.
     *
     * @param frameBody the error frame's body
     * @return the error object
     */
    private static Map<String, Object> errorOf(Map<String, Object> frameBody) {
        Object details = frameBody.get(E2AResponse.BODY_DETAILS);
        String code = details instanceof Map<?, ?> map && map.get(E2AResponse.BODY_CODE) instanceof String business
                ? business : String.valueOf(frameBody.get(E2AResponse.BODY_CODE));
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", frameBody.get(E2AResponse.BODY_MESSAGE));
        error.put("details", details == null ? Map.of() : details);
        return error;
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
            Object deltaKind = body.get(E2AResponse.BODY_DELTA_KIND);
            if (E2AResponse.DELTA_KIND_TEXT.equals(deltaKind)
                    || E2AResponse.DELTA_KIND_REASONING.equals(deltaKind)) {
                // HTTP carries the visible event, not the bare text used by the E2A WebSocket body.
                // The gateway reads payload.event_type and payload.content from every streamed record.
                Map<String, Object> event = new LinkedHashMap<>(body);
                event.remove(E2AResponse.BODY_DELTA);
                event.remove(E2AResponse.BODY_DELTA_KIND);
                event.put("content", body.get(E2AResponse.BODY_DELTA));
                return event;
            }
            return body.get(E2AResponse.BODY_DELTA);
        }
        return body.get(E2AResponse.BODY_DETAILS) == null ? body : body.get(E2AResponse.BODY_DETAILS);
    }
}
