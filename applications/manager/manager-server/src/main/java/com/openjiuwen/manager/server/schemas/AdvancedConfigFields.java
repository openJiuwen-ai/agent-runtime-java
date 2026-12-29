/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/schemas/advanced_config_fields.py.
 *
 * <p>The four switches of the advanced-config template plus {@code data} validation (same rules as the Gateway
 * copy). Validation failures throw {@link IllegalArgumentException} with the exact Python message.
 *
 * @since 2026-12-18
 */
public final class AdvancedConfigFields {
    /** Boolean switch keys in declaration order ({@code ADVANCED_CONFIG_BOOL_FIELDS}). */
    public static final List<String> ADVANCED_CONFIG_BOOL_FIELDS = List.of(
        "progressive_tool_enabled",
        "progressive_tool_optimize",
        "a4p_enabled",
        "enable_kv_cache_affinity");

    /** Default switch values ({@code DEFAULT_ADVANCED_CONFIG_SWITCHES}), insertion ordered and unmodifiable. */
    public static final Map<String, Boolean> DEFAULT_ADVANCED_CONFIG_SWITCHES = FieldSupport.orderedBooleans(
        "progressive_tool_enabled", true,
        "progressive_tool_optimize", false,
        "a4p_enabled", false,
        "enable_kv_cache_affinity", false);

    private AdvancedConfigFields() {
    }

    /**
     * {@code data} must be null or a JSON object.
     *
     * @param data raw value
     * @return the object, or empty for null
     * @throws IllegalArgumentException when {@code data} is not an object
     */
    public static Optional<Map<String, Object>> validateAdvancedConfigData(Object data) {
        return FieldSupport.validateObjectOrNull(data,
            "advanced_config_template.data must be a JSON object or null");
    }

    /**
     * Normalizes only the switches present in the payload (update semantics).
     *
     * @param payload request payload
     * @return normalized switches
     */
    public static Map<String, Boolean> normalizeAdvancedConfigSwitches(Map<String, ?> payload) {
        return normalizeAdvancedConfigSwitches(payload, false);
    }

    /**
     * Validates and normalizes the four boolean switches.
     *
     * <p>With {@code requireAll=true} all four keys must be present (create); otherwise only present keys are
     * normalized (update). Unknown keys are not rejected here: callers may pass a whole update row and unknown
     * business keys are ignored by the schema ({@code extra=ignore}); only invalid switch values are rejected.
     *
     * @param payload request payload
     * @param requireAll whether every switch must be present
     * @return normalized switches in {@link #ADVANCED_CONFIG_BOOL_FIELDS} order
     * @throws IllegalArgumentException when a key is missing (requireAll) or not a boolean
     */
    public static Map<String, Boolean> normalizeAdvancedConfigSwitches(Map<String, ?> payload, boolean requireAll) {
        return FieldSupport.normalizeSwitches(
            payload, ADVANCED_CONFIG_BOOL_FIELDS, "advanced_config_template", requireAll);
    }
}
