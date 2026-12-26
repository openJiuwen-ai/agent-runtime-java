/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * JSON access for the E2A wire codecs.
 *
 * <p>The mapper omits null-valued properties, which is how invariant I7 (absent optional fields) is kept for
 * types that are serialized through bean serialization. Frames are built as maps so that field order and
 * presence are explicit.
 *
 * @since 2026-12-18
 */
public final class E2AJson {

    /** Shared mapper for the protocol layer. */
    public static final ObjectMapper MAPPER = new ObjectMapper();

    /** Type of a decoded JSON object. */
    public static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private E2AJson() {
    }

    /**
     * Decode one JSON object.
     *
     * @param json JSON text
     * @return the decoded object, insertion ordered
     * @throws IllegalArgumentException when the text is not a JSON object
     */
    public static Map<String, Object> readMap(String json) {
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("not a JSON object: " + error.getOriginalMessage(), error);
        }
    }

    /**
     * Encode a value to compact JSON.
     *
     * @param value value to encode
     * @return compact JSON text
     * @throws IllegalArgumentException when the value cannot be encoded
     */
    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("cannot encode value: " + error.getOriginalMessage(), error);
        }
    }
}
