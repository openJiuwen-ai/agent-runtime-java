/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One response frame sent to the gateway.
 *
 * <p>Phase one uses three shapes, built by the factory methods:
 * <ul>
 *   <li>{@link #complete}, a terminal frame whose {@code body.result} is a business result or the closing event
 *       ({@code chat.final}, {@code chat.ask_user_question}, {@code runtime.accepted})</li>
 *   <li>{@link #chunk}, an intermediate frame whose {@code body.delta} is a visible event</li>
 *   <li>{@link #error}, a terminal failure whose business code is at {@code body.details.code}</li>
 * </ul>
 * The gateway reads the business payload of an error frame from {@code body.details}, so the business code
 * must sit there and not only at {@code body.code}.
 *
 * @param protocolVersion value of {@code protocol_version}
 * @param responseId id of this frame
 * @param requestId the request this frame answers
 * @param sequence position of this frame within the answer, starting at 0
 * @param isFinalFrame whether this is the last frame of the answer
 * @param status one of {@code succeeded}, {@code failed}, {@code in_progress}
 * @param responseKind one of {@code e2a.complete}, {@code e2a.chunk}, {@code e2a.error}
 * @param timestamp time the frame was produced
 * @param body frame payload
 * @param channel echoed ingress name, may be null
 * @param isStream whether the answered request was streamed
 * @since 2026-12-18
 */
public record E2AResponse(String protocolVersion, String responseId, String requestId, int sequence,
        boolean isFinalFrame, String status, String responseKind, String timestamp, Map<String, Object> body,
        String channel, boolean isStream) {
    /** Key of the fixed E2A-level code in an error body. */
    public static final String BODY_CODE = "code";

    /** Key of the human readable text in an error body. */
    public static final String BODY_MESSAGE = "message";

    /** Key of the business payload in an error body; the gateway extracts this object. */
    public static final String BODY_DETAILS = "details";

    /** Key of the business payload in a terminal success body. */
    public static final String BODY_RESULT = "result";

    /** Key of the visible event in an intermediate frame body. */
    public static final String BODY_DELTA = "delta";

    /** Key of the delta classification in an intermediate frame body. */
    public static final String BODY_DELTA_KIND = "delta_kind";

    /** Key of the event type inside an event and in an intermediate frame body. */
    public static final String BODY_EVENT_TYPE = "event_type";

    /** Delta kind of every event except text and reasoning deltas. */
    public static final String DELTA_KIND_CUSTOM = "custom";

    /** Delta kind of a {@code chat.delta} event. */
    public static final String DELTA_KIND_TEXT = "text";

    /** Delta kind of a {@code chat.reasoning} event. */
    public static final String DELTA_KIND_REASONING = "reasoning";

    /** Event type of a text delta. */
    public static final String EVENT_CHAT_DELTA = "chat.delta";

    /** Event type of a reasoning delta. */
    public static final String EVENT_CHAT_REASONING = "chat.reasoning";

    /** Event type of the final event of a stream. */
    public static final String EVENT_CHAT_FINAL = "chat.final";

    /** Event type of the error event emitted before the final event. */
    public static final String EVENT_CHAT_ERROR = "chat.error";

    /** Event type of a tool approval request. */
    public static final String EVENT_ASK_USER_QUESTION = "chat.ask_user_question";

    /** Event type confirming that an approval answer was accepted. */
    public static final String EVENT_RUNTIME_ACCEPTED = "runtime.accepted";

    /** Event type of one history record. */
    public static final String EVENT_HISTORY_MESSAGE = "history.message";

    /** Event type of the task list snapshot a session restores its todo panel with. */
    public static final String EVENT_TODO_UPDATED = "todo.updated";

    private static final String RESPONSE_ID_PREFIX = "resp-";

    /** Source chunk type that marks a reasoning delta. */
    private static final String SOURCE_CHUNK_TYPE_REASONING = "llm_reasoning";

    /** Event key carrying the delta text. */
    private static final String EVENT_CONTENT = "content";

    /** Event key carrying the source chunk type. */
    private static final String EVENT_SOURCE_CHUNK_TYPE = "source_chunk_type";

    /** Lifted identity and attribution keys of a chat delta. */
    private static final String[] LIFTED_EVENT_KEYS = {"rid", "role", "member_name", "session_id", "request_id",
        "seq", "stream_id"};

    public E2AResponse {
        body = body == null ? new LinkedHashMap<>() : body;
        timestamp = timestamp == null ? Instant.now().toString() : timestamp;
    }

    /**
     * Copy of this frame at another position in the answer.
     *
     * @param value position within the answer
     * @return the copy
     */
    public E2AResponse withSequence(int value) {
        return new E2AResponse(protocolVersion, responseId, requestId, value, isFinalFrame, status, responseKind,
                timestamp, body, channel, isStream);
    }

    /**
     * Build a terminal success frame at sequence 0 for a non-streamed request.
     *
     * @param requestId the request being answered
     * @param result business result placed at {@code body.result}
     * @param channel echoed ingress name
     * @return the frame
     */
    public static E2AResponse complete(String requestId, Map<String, Object> result, String channel) {
        return complete(requestId, result, channel, false, 0);
    }

    /**
     * Build a terminal success frame at a given sequence.
     *
     * @param requestId the request being answered
     * @param result business result or closing event placed at {@code body.result}
     * @param channel echoed ingress name
     * @param isStream whether the answered request was streamed
     * @param sequence position within the answer
     * @return the frame
     */
    public static E2AResponse complete(String requestId, Map<String, Object> result, String channel, boolean isStream,
        int sequence) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(BODY_RESULT, result == null ? new LinkedHashMap<>() : result);
        return of(Shape.COMPLETE, requestId, sequence, body, new Ingress(channel, isStream));
    }

    /**
     * Build an intermediate frame carrying a visible event.
     *
     * <p>A {@code chat.delta} event is flattened to the {@code text} or {@code reasoning} delta kind the gateway
     * expects, and its identity fields are lifted to the frame body; every other event keeps the {@code custom}
     * delta kind with the whole event as the delta.
     *
     * @param requestId the request being answered
     * @param event visible event, must carry {@code event_type}
     * @param channel echoed ingress name
     * @param sequence position within the answer
     * @return the frame
     */
    public static E2AResponse chunk(String requestId, Map<String, Object> event, String channel, int sequence) {
        Map<String, Object> body = new LinkedHashMap<>();
        Object eventType = event.get(BODY_EVENT_TYPE);
        if (EVENT_CHAT_DELTA.equals(eventType)) {
            boolean isReasoning = SOURCE_CHUNK_TYPE_REASONING.equals(event.get(EVENT_SOURCE_CHUNK_TYPE));
            body.put(BODY_DELTA_KIND, isReasoning ? DELTA_KIND_REASONING : DELTA_KIND_TEXT);
            body.put(BODY_DELTA, event.getOrDefault(EVENT_CONTENT, ""));
            body.put(BODY_EVENT_TYPE, eventType);
            // Written even when absent: the gateway reads this key on every chat.delta frame.
            body.put(EVENT_SOURCE_CHUNK_TYPE, event.get(EVENT_SOURCE_CHUNK_TYPE));
            for (String key : LIFTED_EVENT_KEYS) {
                Object value = event.get(key);
                if (value != null) {
                    body.put(key, value);
                }
            }
        } else {
            body.put(BODY_DELTA_KIND, DELTA_KIND_CUSTOM);
            body.put(BODY_DELTA, event);
            body.put(BODY_EVENT_TYPE, eventType);
        }
        return of(Shape.CHUNK, requestId, sequence, body, new Ingress(channel, true));
    }

    /**
     * Build a terminal error frame at sequence 0.
     *
     * @param requestId the request being answered, may be null when the request could not be read
     * @param code business code placed at {@code body.details.code}
     * @param message human readable text
     * @param channel echoed ingress name
     * @return the frame
     */
    public static E2AResponse error(String requestId, String code, String message, String channel) {
        return error(requestId, code, message, channel, 0, false);
    }

    /**
     * Build a terminal error frame at a given sequence.
     *
     * @param requestId the request being answered, may be null when the request could not be read
     * @param code business code placed at {@code body.details.code}
     * @param message human readable text
     * @param channel echoed ingress name
     * @param sequence position within the answer
     * @param isStream whether the answered request was streamed
     * @return the frame
     */
    public static E2AResponse error(String requestId, String code, String message, String channel, int sequence,
        boolean isStream) {
        return error(requestId, code, message, channel, sequence, isStream, Map.of());
    }

    /**
     * Build a terminal error frame with further fields for the caller.
     *
     * @param requestId the request being answered, may be null when the request could not be read
     * @param code business code placed at {@code body.details.code}
     * @param message human readable text
     * @param channel echoed ingress name
     * @param sequence position within the answer
     * @param isStream whether the answered request was streamed
     * @param extra fields placed next to the code in {@code body.details}
     * @return the frame
     */
    public static E2AResponse error(String requestId, String code, String message, String channel, int sequence,
        boolean isStream, Map<String, Object> extra) {
        Map<String, Object> details = new LinkedHashMap<>(extra);
        details.put(BODY_CODE, code);
        details.put("error", message == null ? "request failed" : message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(BODY_CODE, E2AConstants.BODY_CODE_AGENT_ERROR);
        body.put(BODY_MESSAGE, details.get("error"));
        body.put(BODY_DETAILS, details);
        return of(Shape.ERROR, requestId, sequence, body, new Ingress(channel, isStream));
    }

    /**
     * Build a terminal frame for an inbound message that could not be parsed.
     *
     * @param message description of the parse failure
     * @return the frame, with response id {@code invalid-json}
     */
    public static E2AResponse invalidJson(String message) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put(BODY_CODE, E2AConstants.CODE_INVALID_JSON);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(BODY_CODE, E2AConstants.CODE_INVALID_JSON);
        body.put(BODY_MESSAGE, message);
        body.put(BODY_DETAILS, details);
        return new E2AResponse(E2AConstants.PROTOCOL_VERSION, E2AConstants.RESPONSE_ID_INVALID_JSON, null, 0, true,
                E2AConstants.STATUS_FAILED, E2AConstants.KIND_ERROR, Instant.now().toString(), body, null, false);
    }

    private static E2AResponse of(Shape shape, String requestId, int sequence, Map<String, Object> body,
        Ingress ingress) {
        String responseId = RESPONSE_ID_PREFIX + (requestId == null ? "" : requestId);
        return new E2AResponse(E2AConstants.PROTOCOL_VERSION, responseId, requestId, sequence, shape.isFinalFrame,
                shape.status, shape.kind, Instant.now().toString(), body, ingress.channel, ingress.isStream);
    }

    /** Fixed frame shapes with their final flag, status and response kind. */
    private enum Shape {
        /** Terminal success frame. */
        COMPLETE(true, E2AConstants.STATUS_SUCCEEDED, E2AConstants.KIND_COMPLETE),
        /** Intermediate frame carrying a visible event. */
        CHUNK(false, E2AConstants.STATUS_IN_PROGRESS, E2AConstants.KIND_CHUNK),
        /** Terminal failure frame. */
        ERROR(true, E2AConstants.STATUS_FAILED, E2AConstants.KIND_ERROR);

        private final boolean isFinalFrame;
        private final String status;
        private final String kind;

        Shape(boolean isFinalFrame, String status, String kind) {
            this.isFinalFrame = isFinalFrame;
            this.status = status;
            this.kind = kind;
        }
    }

    /**
     * Ingress attributes echoed by a frame.
     *
     * @param channel echoed ingress name, may be null
     * @param isStream whether the answered request was streamed
     */
    private record Ingress(String channel, boolean isStream) {
    }

    /**
     * Encode the frame to its wire form. Null optional fields are left out.
     *
     * @return an insertion ordered map ready for JSON encoding
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocol_version", protocolVersion);
        out.put("response_id", responseId);
        if (requestId != null) {
            out.put("request_id", requestId);
        }
        out.put("sequence", sequence);
        out.put("is_final", isFinalFrame);
        out.put("status", status);
        out.put("response_kind", responseKind);
        out.put("timestamp", timestamp);
        out.put("identity_origin", IdentityOrigin.AGENT.value());
        if (channel != null) {
            out.put("channel", channel);
        }
        out.put("is_stream", isStream);
        out.put("body", body);
        return out;
    }
}
