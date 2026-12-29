/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * Port of service/envelope.py (Envelope): the single entry message of the framework (design
 * section 5). {@code type} is both the routing key and the REST path segment
 * ({@code POST <prefix>/<type>}).
 *
 * <p>JSON: {@code {"type", "metadata", "rawdata", "version"}}; {@code version} defaults to
 * {@code "1"} when absent.
 *
 * @param <T> request payload type ({@code Map<String, Object>} for untyped handlers)
 * @param type message type
 * @param metadata request metadata
 * @param rawdata request payload
 * @param version envelope schema version
 * @since 2026-12-18
 */
@JsonPropertyOrder({"type", "metadata", "rawdata", "version"})
public record Envelope<T>(
    @JsonProperty("type") String type,
    @JsonProperty("metadata") Metadata metadata,
    @JsonProperty("rawdata") T rawdata,
    @JsonProperty("version") String version) {

    /** Default envelope version. */
    public static final String DEFAULT_VERSION = "1";

    /**
     * Canonical constructor; a {@code null} version becomes {@code "1"}.
     */
    public Envelope {
        version = version == null ? DEFAULT_VERSION : version;
    }

    /**
     * Envelope with the default version.
     *
     * @param type message type
     * @param metadata metadata
     * @param rawdata payload
     */
    public Envelope(String type, Metadata metadata, T rawdata) {
        this(type, metadata, rawdata, DEFAULT_VERSION);
    }

    /**
     * Python {@code to_dict}; a typed payload is left to Jackson (Python dumps a pydantic model in
     * JSON mode).
     *
     * @return ordered mapping
     */
    public Map<String, Object> toDict() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("metadata", metadata.toDict());
        out.put("rawdata", rawdata);
        out.put("version", version);
        return out;
    }

    /**
     * Python {@code from_dict}: an absent metadata block raises like a missing request_id, an
     * absent rawdata becomes an empty map and an absent version {@code "1"}.
     *
     * @param data mapping
     * @return the envelope with a map payload
     * @throws IllegalArgumentException for a missing {@code type} or {@code metadata.request_id}
     */
    public static Envelope<Map<String, Object>> fromDict(Map<String, ?> data) {
        Object type = EnvelopeMaps.require(data, "type");
        Object version = data.containsKey("version") ? data.get("version") : DEFAULT_VERSION;
        return new Envelope<>(
            type == null ? null : type.toString(),
            Metadata.fromDict(EnvelopeMaps.mapOrEmpty(data, "metadata")),
            EnvelopeMaps.mapOrEmpty(data, "rawdata"),
            version == null ? null : version.toString());
    }
}
