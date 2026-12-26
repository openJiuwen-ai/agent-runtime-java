/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import java.util.Map;
import java.util.Set;

/**
 * Extracts displayable text from the chunk payloads the orchestrator delivers.
 *
 * <p>The orchestrator delivers chunk data as a String or as a Map. A Map may carry the text directly, nest it under
 * {@code payload}, or wrap it in an {@code output} envelope. Chunks whose {@code type} marks them as tool traffic
 * or usage accounting are never treated as text.
 *
 * @since 2026-12-18
 */
public final class ChunkText {

    /** Chunk types that never contribute displayable text. */
    private static final Set<String> NON_TEXT_CHUNK_TYPES = Set.of(
            "llm_reasoning", "llm_usage", "task_output", "tool_output", "tool_call", "tool_result", "tool_update");

    private ChunkText() {
    }

    /**
     * Extract text from a chunk payload.
     *
     * @param data the chunk data, a String or a Map
     * @return the text, empty when the payload carries none
     */
    public static String extract(Object data) {
        if (data instanceof String value) {
            return value;
        }
        if (data instanceof Map<?, ?> map) {
            String type = string(map.get("type"));
            if (NON_TEXT_CHUNK_TYPES.contains(type)) {
                return "";
            }
            String direct = firstText(map, "content", "text", "delta");
            if (!direct.isEmpty()) {
                return direct;
            }
            Object payload = map.get("payload");
            if (payload instanceof Map<?, ?> payloadMap) {
                String nested = firstText(payloadMap, "content", "text", "delta");
                if (!nested.isEmpty()) {
                    return nested;
                }
                return extractOutput(payloadMap.get("output"));
            }
            return extractOutput(map.get("output"));
        }
        return "";
    }

    private static String firstText(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value instanceof String candidate && !candidate.isEmpty()) {
                return candidate;
            }
        }
        return "";
    }

    private static String extractOutput(Object output) {
        if (output instanceof String value) {
            return value;
        }
        if (output instanceof Map<?, ?> map) {
            String direct = firstText(map, "content", "text", "delta");
            return direct.isEmpty() ? extractOutput(map.get("output")) : direct;
        }
        return "";
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
