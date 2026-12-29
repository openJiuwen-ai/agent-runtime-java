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
 * Port of service/envelope.py (StreamChunk): one chunk of a streaming response, sent as an SSE
 * {@code data:} line. {@code sequence} increases from 1; the last chunk has {@code is_final=true}.
 *
 * @param sequence 1-based sequence number
 * @param isFinal whether this is the last chunk
 * @param metadata request metadata
 * @param rawdata chunk payload
 * @param errorCode error code or {@code null}
 * @param errorMessage error message or {@code null}
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonPropertyOrder({"sequence", "is_final", "metadata", "rawdata", "error_code", "error_message"})
public record StreamChunk(
    @JsonProperty("sequence") int sequence,
    @JsonProperty("is_final") boolean isFinal,
    @JsonProperty("metadata") Metadata metadata,
    @JsonProperty("rawdata") Map<String, Object> rawdata,
    @JsonProperty("error_code") String errorCode,
    @JsonProperty("error_message") String errorMessage) {

    /**
     * Canonical constructor; a {@code null} rawdata becomes an empty map.
     */
    public StreamChunk {
        rawdata = rawdata == null ? new LinkedHashMap<>() : rawdata;
    }

    /**
     * Python {@code to_dict}.
     *
     * @return ordered mapping
     */
    public Map<String, Object> toDict() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sequence", sequence);
        out.put("is_final", isFinal);
        out.put("metadata", metadata.toDict());
        out.put("rawdata", rawdata);
        out.put("error_code", errorCode);
        out.put("error_message", errorMessage);
        return out;
    }

    /**
     * Python {@code from_dict}.
     *
     * @param data mapping
     * @return the chunk
     * @throws IllegalArgumentException for a missing {@code sequence}
     */
    public static StreamChunk fromDict(Map<String, ?> data) {
        Object sequence = EnvelopeMaps.require(data, "sequence");
        Object isFinal = data.get("is_final");
        return new StreamChunk(
            sequence instanceof Number ? ((Number) sequence).intValue() : Integer.parseInt(sequence.toString().strip()),
            Boolean.TRUE.equals(isFinal),
            Metadata.fromDict(EnvelopeMaps.mapOrEmpty(data, "metadata")),
            EnvelopeMaps.mapOrEmpty(data, "rawdata"),
            EnvelopeMaps.optString(data, "error_code"),
            EnvelopeMaps.optString(data, "error_message"));
    }
}
