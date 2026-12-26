/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * One line of {@code history.jsonl}.
 *
 * <p>The record is a hybrid shape: standard fields are stored as named columns, and the event payload of a
 * tool record is stored both under {@code event_payload} and flattened at the top level, as Python 0.2.5 does.
 *
 * @param id record identifier, unique inside the session
 * @param role {@code user}, {@code assistant}, {@code system} or {@code tool}
 * @param requestId request that produced the record
 * @param channelId ingress the request arrived on
 * @param timestamp epoch seconds
 * @param content message text, or the result text of a tool result event
 * @param eventType event type for tool records, empty otherwise
 * @param terminalStatus {@code completed} or {@code cancelled} on assistant records
 * @param reasoningContent reasoning text of an assistant record
 * @param reasoningUpdatedAt epoch seconds of the reasoning text
 * @param eventPayload the tool event, immutable
 * @since 2026-12-18
 */
public record HistoryRecord(String id, String role, String requestId, String channelId, double timestamp,
        String content, String eventType, String terminalStatus, String reasoningContent,
        double reasoningUpdatedAt, Map<String, Object> eventPayload) {

    private static final int SCHEMA_VERSION = 1;
    private static final Set<String> ROLES = Set.of("user", "assistant", "system", "tool");
    private static final Set<String> STANDARD_KEYS = Set.of("id", "role", "request_id", "channel_id", "timestamp",
        "content", "event_type", "terminal_status", "reasoning_content", "reasoning_updated_at", "event_payload",
        "schema_version");

    /**
     * Normalizes the fields: trims text, coerces an unknown role to {@code user}, freezes the payload.
     */
    public HistoryRecord {
        id = text(id);
        role = ROLES.contains(role) ? role : "user";
        requestId = text(requestId);
        channelId = text(channelId);
        content = content == null ? "" : content;
        eventType = text(eventType);
        terminalStatus = text(terminalStatus);
        reasoningContent = reasoningContent == null ? "" : reasoningContent;
        eventPayload = immutableMap(eventPayload);
    }

    /**
     * Creates the record of a user message.
     *
     * @param requestId request that carried the message
     * @param channelId ingress name
     * @param content message text
     * @param timestamp epoch seconds
     * @return the record
     */
    public static HistoryRecord user(String requestId, String channelId, String content, double timestamp) {
        return new HistoryRecord(requestId + ":user", "user", requestId, channelId, timestamp, content, "", "", "",
                0.0D, Map.of("stream_id", requestId, "sequence", 0));
    }

    /**
     * Creates the closing record of an assistant turn.
     *
     * @param requestId request that ran the turn
     * @param channelId ingress name
     * @param content assistant text
     * @param timestamp epoch seconds
     * @param terminalStatus {@code completed} or {@code cancelled}
     * @param reasoningContent reasoning text of the turn
     * @param reasoningUpdatedAt epoch seconds of the reasoning text
     * @param terminalDetails closing diagnostics such as stream id and sequence
     * @return the record
     */
    public static HistoryRecord assistant(String requestId, String channelId, String content, double timestamp,
            String terminalStatus, String reasoningContent, double reasoningUpdatedAt,
            Map<String, Object> terminalDetails) {
        return new HistoryRecord(requestId + ":assistant", "assistant", requestId, channelId, timestamp, content,
                "chat.final", terminalStatus, reasoningContent, reasoningUpdatedAt, terminalDetails);
    }

    /**
     * Creates the record of one tool event. The event's {@code event_type} and {@code timestamp} become columns;
     * the rest is the payload.
     *
     * @param requestId request that ran the tool
     * @param channelId ingress name
     * @param event the visible event
     * @param ordinal position of the event inside the request
     * @return the record
     */
    public static HistoryRecord toolEvent(String requestId, String channelId, Map<String, Object> event,
            int ordinal) {
        Map<String, Object> payload = new LinkedHashMap<>(event == null ? Map.of() : event);
        String eventType = text(payload.remove("event_type"));
        double timestamp = number(payload.remove("timestamp"));
        String reasoning = text(payload.get("reasoning_content"));
        double reasoningAt = number(payload.get("reasoning_updated_at"));
        String content = "chat.tool_result".equals(eventType) ? text(payload.get("result")) : "";
        return new HistoryRecord(requestId + ":" + eventType + ":" + Math.max(0, ordinal), "assistant", requestId,
                channelId, timestamp, content, eventType, "", reasoning, reasoningAt, payload);
    }

    /**
     * Serializes to the persisted shape, flattening the payload as Python 0.2.5 does.
     *
     * @return a mutable map ready for serialization
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", SCHEMA_VERSION);
        out.put("id", id);
        out.put("role", role);
        out.put("request_id", requestId);
        out.put("channel_id", channelId);
        out.put("timestamp", timestamp);
        out.put("content", content);
        if (!eventType.isEmpty()) {
            out.put("event_type", eventType);
        }
        if (!terminalStatus.isEmpty()) {
            out.put("terminal_status", terminalStatus);
        }
        if (!reasoningContent.isEmpty()) {
            out.put("reasoning_content", reasoningContent);
            if (reasoningUpdatedAt > 0.0D) {
                out.put("reasoning_updated_at", reasoningUpdatedAt);
            }
        }
        if (!eventPayload.isEmpty()) {
            out.put("event_payload", eventPayload);
            eventPayload.forEach(out::putIfAbsent);
        }
        return out;
    }

    /**
     * Parses one persisted line. When the line has an event type but no payload column, every non-standard
     * key is collected into the payload, so flattened Python records round-trip.
     *
     * @param value the parsed JSON object
     * @return the record
     */
    public static HistoryRecord fromMap(Map<String, Object> value) {
        Map<String, Object> payload = map(value.get("event_payload"));
        if (payload.isEmpty() && !text(value.get("event_type")).isEmpty()) {
            payload = new LinkedHashMap<>();
            Set<String> keys = new HashSet<>(value.keySet());
            keys.removeAll(STANDARD_KEYS);
            for (String key : keys) {
                payload.put(key, value.get(key));
            }
        }
        return new HistoryRecord(text(value.get("id")), text(value.get("role")), text(value.get("request_id")),
                text(value.get("channel_id")), number(value.get("timestamp")),
                value.get("content") == null ? "" : String.valueOf(value.get("content")),
                text(value.get("event_type")), text(value.get("terminal_status")),
                value.get("reasoning_content") == null ? "" : String.valueOf(value.get("reasoning_content")),
                number(value.get("reasoning_updated_at")), payload);
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, item) -> copy.put(String.valueOf(key), item));
        return copy;
    }

    private static Map<String, Object> immutableMap(Map<String, Object> value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(text(value));
        } catch (NumberFormatException ignored) {
            return 0.0D;
        }
    }
}
