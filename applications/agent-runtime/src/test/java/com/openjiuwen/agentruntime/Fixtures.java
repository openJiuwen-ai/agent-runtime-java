/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Test helper that builds Python-dict-shaped fixtures ({@code LinkedHashMap}/{@code ArrayList}, nulls allowed) from
 * JSON text, so ported Python literals stay readable. Single quotes are accepted as string delimiters.
 *
 * @since 2026-12-18
 */
public final class Fixtures {
    private static final ObjectMapper JSON = new ObjectMapper()
        .configure(JsonParser.Feature.ALLOW_SINGLE_QUOTES, true);

    private Fixtures() {
    }

    /**
     * Parses a JSON object.
     *
     * @param json JSON text (single quotes allowed)
     * @return mutable insertion-ordered map
     */
    public static Map<String, Object> map(String json) {
        try {
            return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("bad fixture: " + json, exc);
        }
    }

    /**
     * Parses a JSON array.
     *
     * @param json JSON text (single quotes allowed)
     * @return mutable list
     */
    public static List<Object> list(String json) {
        try {
            return JSON.readValue(json, new TypeReference<ArrayList<Object>>() { });
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("bad fixture: " + json, exc);
        }
    }

    /**
     * Parses a JSON array of objects.
     *
     * @param json JSON text (single quotes allowed)
     * @return mutable list of maps
     */
    public static List<Map<String, Object>> maps(String json) {
        try {
            return JSON.readValue(json, new TypeReference<ArrayList<Map<String, Object>>>() { });
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("bad fixture: " + json, exc);
        }
    }

    /**
     * Python {@code dict(base, **overrides)}: a shallow copy of {@code base} with the given keys replaced.
     *
     * @param base base map
     * @param keyValues alternating keys and values
     * @return the new map
     */
    public static Map<String, Object> with(Map<String, Object> base, Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /**
     * Deep copy through JSON (Python {@code copy.deepcopy} of plain data).
     *
     * @param value map
     * @return the copy
     */
    public static Map<String, Object> deepCopy(Map<String, Object> value) {
        try {
            return map(JSON.writeValueAsString(value));
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("cannot copy fixture", exc);
        }
    }
}
