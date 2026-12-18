/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * Port of service/envelope.py (Metadata): request metadata. {@code request_id} is required (the
 * idempotency key and tracing key); {@code extra} extends it without breaking the schema. All
 * fields are always serialized, {@code null} included, exactly like Python {@code to_dict}.
 *
 * @param requestId request id (required)
 * @param userId user id
 * @param chatId chat id
 * @param sessionId session id
 * @param botId bot id
 * @param channel channel
 * @param timestamp Unix timestamp in seconds (float)
 * @param traceId trace id
 * @param instanceId instance id
 * @param extra free-form extension map, never {@code null}
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonPropertyOrder({"request_id", "user_id", "chat_id", "session_id", "bot_id", "channel", "timestamp",
    "trace_id", "instance_id", "extra"})
public record Metadata(
    @JsonProperty("request_id") String requestId,
    @JsonProperty("user_id") String userId,
    @JsonProperty("chat_id") String chatId,
    @JsonProperty("session_id") String sessionId,
    @JsonProperty("bot_id") String botId,
    @JsonProperty("channel") String channel,
    @JsonProperty("timestamp") Double timestamp,
    @JsonProperty("trace_id") String traceId,
    @JsonProperty("instance_id") String instanceId,
    @JsonProperty("extra") Map<String, Object> extra) {

    /**
     * Canonical constructor; a {@code null} extra becomes an empty map.
     */
    public Metadata {
        extra = extra == null ? new LinkedHashMap<>() : extra;
    }

    /**
     * Metadata with only the request id.
     *
     * @param requestId request id
     */
    public Metadata(String requestId) {
        this(requestId, null, null, null, null, null, null, null, null, null);
    }

    /**
     * Python {@code to_dict}: every key present, {@code extra} copied.
     *
     * @return ordered mapping
     */
    public Map<String, Object> toDict() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("request_id", requestId);
        out.put("user_id", userId);
        out.put("chat_id", chatId);
        out.put("session_id", sessionId);
        out.put("bot_id", botId);
        out.put("channel", channel);
        out.put("timestamp", timestamp);
        out.put("trace_id", traceId);
        out.put("instance_id", instanceId);
        out.put("extra", new LinkedHashMap<>(extra));
        return out;
    }

    /**
     * Python {@code from_dict}.
     *
     * @param data mapping
     * @return the metadata
     * @throws IllegalArgumentException when {@code request_id} is missing (Python KeyError)
     */
    public static Metadata fromDict(Map<String, ?> data) {
        Object requestId = EnvelopeMaps.require(data, "request_id");
        return new Metadata(
            requestId == null ? null : requestId.toString(),
            EnvelopeMaps.optString(data, "user_id"),
            EnvelopeMaps.optString(data, "chat_id"),
            EnvelopeMaps.optString(data, "session_id"),
            EnvelopeMaps.optString(data, "bot_id"),
            EnvelopeMaps.optString(data, "channel"),
            EnvelopeMaps.optDouble(data, "timestamp"),
            EnvelopeMaps.optString(data, "trace_id"),
            EnvelopeMaps.optString(data, "instance_id"),
            EnvelopeMaps.mapOrEmpty(data, "extra"));
    }
}
