/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/schemas/recommendation_fields.py.
 *
 * <p>Recommendation template switches, {@code model} and {@code data} validation. Validation failures throw
 * {@link IllegalArgumentException} with the exact Python {@code ValueError} message.
 *
 * @since 2026-12-18
 */
public final class RecommendationFields {
    /** Boolean switch keys in declaration order ({@code RECOMMENDATION_BOOL_FIELDS}). */
    public static final List<String> RECOMMENDATION_BOOL_FIELDS = List.of(
        "topic_enabled",
        "prompt_enabled");

    /** Default switch values ({@code DEFAULT_RECOMMENDATION_SWITCHES}), insertion ordered and unmodifiable. */
    public static final Map<String, Boolean> DEFAULT_RECOMMENDATION_SWITCHES = FieldSupport.orderedBooleans(
        "topic_enabled", false,
        "prompt_enabled", true);

    /** Maximum length of {@code model} ({@code RECOMMENDATION_MODEL_MAX_LENGTH}). */
    public static final int RECOMMENDATION_MODEL_MAX_LENGTH = 128;

    private static final List<String> CREDENTIAL_NEEDLES = List.of(
        "api_key", "apikey", "secret", "password", "bearer ");

    private RecommendationFields() {
    }

    /**
     * {@code data} must be null or a JSON object.
     *
     * @param data raw value
     * @return the object, or empty for null
     * @throws IllegalArgumentException when {@code data} is not an object
     */
    public static Optional<Map<String, Object>> validateRecommendationData(Object data) {
        return FieldSupport.validateObjectOrNull(data,
            "recommendation_template.data must be a JSON object or null");
    }

    /**
     * {@code model} only stores a model_template.template_id; credential-like values are rejected.
     *
     * @param raw raw value ({@code str()}-converted like Python)
     * @return the stripped model id, or an empty string
     * @throws IllegalArgumentException for credential-like or too long values
     */
    public static String normalizeRecommendationModel(Object raw) {
        String value = FieldSupport.pyStr(raw).strip();
        if (value.isEmpty()) {
            return "";
        }
        String lowered = value.toLowerCase(Locale.ROOT);
        for (String needle : CREDENTIAL_NEEDLES) {
            if (lowered.contains(needle)) {
                throw new IllegalArgumentException(
                    "recommendation_template.model must be a model template id, not credentials");
            }
        }
        if (value.codePointCount(0, value.length()) > RECOMMENDATION_MODEL_MAX_LENGTH) {
            throw new IllegalArgumentException(
                "recommendation_template.model must be at most " + RECOMMENDATION_MODEL_MAX_LENGTH + " characters");
        }
        return value;
    }

    /**
     * Normalizes only the switches present in the payload (patch semantics).
     *
     * @param payload request payload
     * @return normalized switches
     */
    public static Map<String, Boolean> normalizeRecommendationSwitches(Map<String, ?> payload) {
        return normalizeRecommendationSwitches(payload, false);
    }

    /**
     * Validates and normalizes the Recommendation boolean switches.
     *
     * @param payload request payload
     * @param requireAll whether every switch must be present (create)
     * @return normalized switches in {@link #RECOMMENDATION_BOOL_FIELDS} order
     * @throws IllegalArgumentException when a key is missing (requireAll) or not a boolean
     */
    public static Map<String, Boolean> normalizeRecommendationSwitches(Map<String, ?> payload, boolean requireAll) {
        return FieldSupport.normalizeSwitches(
            payload, RECOMMENDATION_BOOL_FIELDS, "recommendation_template", requireAll);
    }
}
