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
 * Port of service/envelope.py (ResponseEnvelope): unified non-streaming response envelope. Every
 * failure is {@code ok=false} plus {@code error_code} / {@code error_message} (both serialized as
 * {@code null} on success). {@code retry_after} (seconds, optional) is the suggested retry interval
 * for overload errors (rate limiting, queue timeout); it is omitted from the JSON when
 * {@code null}.
 *
 * <p>JSON key order: type, metadata, rawdata, ok, error_code, error_message, version[, retry_after].
 *
 * @param type message type (echoes the request)
 * @param metadata metadata (echoes the request)
 * @param rawdata response payload
 * @param ok success flag
 * @param errorCode error code or {@code null}
 * @param errorMessage error message or {@code null}
 * @param retryAfter retry interval in seconds or {@code null}
 * @param version envelope version
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonPropertyOrder({"type", "metadata", "rawdata", "ok", "error_code", "error_message", "version", "retry_after"})
public record ResponseEnvelope(
    @JsonProperty("type") String type,
    @JsonProperty("metadata") Metadata metadata,
    @JsonProperty("rawdata") Map<String, Object> rawdata,
    @JsonProperty("ok") boolean ok,
    @JsonProperty("error_code") String errorCode,
    @JsonProperty("error_message") String errorMessage,
    @JsonProperty("retry_after") @JsonInclude(JsonInclude.Include.NON_NULL) Integer retryAfter,
    @JsonProperty("version") String version) {

    /**
     * Canonical constructor; a {@code null} version becomes {@code "1"} and a {@code null} rawdata
     * an empty map.
     */
    public ResponseEnvelope {
        version = version == null ? Envelope.DEFAULT_VERSION : version;
        rawdata = rawdata == null ? new LinkedHashMap<>() : rawdata;
    }

    /**
     * Successful response.
     *
     * @param type message type
     * @param metadata metadata
     * @param rawdata payload
     * @return the envelope
     */
    public static ResponseEnvelope success(String type, Metadata metadata, Map<String, Object> rawdata) {
        return new ResponseEnvelope(type, metadata, rawdata, true, null, null, null, Envelope.DEFAULT_VERSION);
    }

    /**
     * Error response with empty rawdata.
     *
     * @param type message type
     * @param metadata metadata
     * @param errorCode error code
     * @param errorMessage error message
     * @param retryAfter retry interval in seconds or {@code null}
     * @return the envelope
     */
    public static ResponseEnvelope error(
        String type, Metadata metadata, String errorCode, String errorMessage, Integer retryAfter) {
        return new ResponseEnvelope(type, metadata, new LinkedHashMap<>(), false, errorCode, errorMessage,
            retryAfter, Envelope.DEFAULT_VERSION);
    }

    /**
     * Python {@code to_dict}: {@code retry_after} only when not {@code null}.
     *
     * @return ordered mapping
     */
    public Map<String, Object> toDict() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("metadata", metadata.toDict());
        body.put("rawdata", rawdata);
        body.put("ok", ok);
        body.put("error_code", errorCode);
        body.put("error_message", errorMessage);
        body.put("version", version);
        if (retryAfter != null) {
            body.put("retry_after", retryAfter);
        }
        return body;
    }

    /**
     * Python {@code from_dict}.
     *
     * @param data mapping
     * @return the envelope
     * @throws IllegalArgumentException for a missing {@code type} or {@code metadata.request_id}
     */
    public static ResponseEnvelope fromDict(Map<String, ?> data) {
        Object type = EnvelopeMaps.require(data, "type");
        Object retryAfter = data.get("retry_after");
        Object ok = data.get("ok");
        Object version = data.containsKey("version") ? data.get("version") : Envelope.DEFAULT_VERSION;
        return new ResponseEnvelope(
            type == null ? null : type.toString(),
            Metadata.fromDict(EnvelopeMaps.mapOrEmpty(data, "metadata")),
            EnvelopeMaps.mapOrEmpty(data, "rawdata"),
            Boolean.TRUE.equals(ok) || ok instanceof Number && ((Number) ok).doubleValue() != 0
                || ok instanceof String && !((String) ok).isEmpty(),
            EnvelopeMaps.optString(data, "error_code"),
            EnvelopeMaps.optString(data, "error_message"),
            retryAfter == null ? null : toInt(retryAfter),
            version == null ? null : version.toString());
    }

    private static Integer toInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return Integer.valueOf(value.toString().strip());
    }
}
