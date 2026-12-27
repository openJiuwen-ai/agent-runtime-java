/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Latest context-window usage observed for a session.
 *
 * @param contextMax window size in tokens
 * @param tokensUsed tokens in use
 * @param rate usage percentage, derived
 * @param isEstimated whether the token count was estimated rather than reported by the model
 * @param model model the usage was measured with
 * @param updatedAt ISO 8601 time of the observation
 * @since 2026-12-18
 */
public record SessionContextUsage(int contextMax, int tokensUsed, double rate, boolean isEstimated, String model,
        String updatedAt) {

    private static final int SCHEMA_VERSION = 1;

    /**
     * Normalizes the snapshot: counters are clamped to zero and the rate is derived from the counters.
     */
    public SessionContextUsage {
        contextMax = Math.max(0, contextMax);
        tokensUsed = Math.max(0, tokensUsed);
        rate = contextMax == 0 ? 0D : Math.min(100D, (double) tokensUsed / contextMax * 100D);
        model = model == null ? "" : model.strip();
        updatedAt = updatedAt == null || updatedAt.isBlank() ? Instant.now().toString() : updatedAt;
    }

    /**
     * Creates a snapshot stamped with the current time.
     *
     * @param contextMax window size in tokens
     * @param tokensUsed tokens in use
     * @param isEstimated whether the count was estimated
     * @param model model the usage was measured with
     * @return the snapshot
     */
    public static SessionContextUsage of(int contextMax, int tokensUsed, boolean isEstimated, String model) {
        return new SessionContextUsage(contextMax, tokensUsed, 0D, isEstimated, model, Instant.now().toString());
    }

    /**
     * Restores a snapshot from its persisted representation.
     *
     * @param source the persisted map
     * @return the snapshot
     */
    public static SessionContextUsage fromMap(Map<String, Object> source) {
        return new SessionContextUsage(integer(source.get("context_max")), integer(source.get("tokens_used")),
                number(source.get("rate")), Boolean.TRUE.equals(source.get("estimated")), text(source.get("model")),
                text(source.get("updated_at")));
    }

    /**
     * Serializes to the persisted shape.
     *
     * @return a mutable map ready for serialization
     */
    public Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schema_version", SCHEMA_VERSION);
        result.put("context_max", contextMax);
        result.put("tokens_used", tokensUsed);
        result.put("rate", rate);
        result.put("estimated", isEstimated);
        result.put("model", model);
        result.put("updated_at", updatedAt);
        return result;
    }

    private static int integer(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0D;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
