/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/schemas/a2ui_fields.py.
 *
 * <p>A2UI template switches, protocol version and {@code data} validation (same rules as the Gateway copy).
 * Validation failures throw {@link IllegalArgumentException} with the exact Python {@code ValueError} message.
 *
 * @since 2026-12-18
 */
public final class A2uiFields {
    /** Supported A2UI protocol versions ({@code SUPPORTED_A2UI_PROTOCOL_VERSIONS}). */
    public static final Set<String> SUPPORTED_A2UI_PROTOCOL_VERSIONS = Set.of("0.8");

    /** Boolean switch keys in declaration order ({@code A2UI_BOOL_FIELDS}). */
    public static final List<String> A2UI_BOOL_FIELDS = List.of(
        "a2ui_enabled",
        "stream_validation_enabled",
        "dev_smoke_tools_enabled");

    /** Default switch values ({@code DEFAULT_A2UI_SWITCHES}), insertion ordered and unmodifiable. */
    public static final Map<String, Boolean> DEFAULT_A2UI_SWITCHES = FieldSupport.orderedBooleans(
        "a2ui_enabled", false,
        "stream_validation_enabled", true,
        "dev_smoke_tools_enabled", false);

    /** Default protocol version ({@code DEFAULT_A2UI_PROTOCOL_VERSION}). */
    public static final String DEFAULT_A2UI_PROTOCOL_VERSION = "0.8";

    private A2uiFields() {
    }

    /**
     * {@code data} must be null or a JSON object.
     *
     * @param data raw value
     * @return the object, or empty for null
     * @throws IllegalArgumentException when {@code data} is not an object
     */
    public static Optional<Map<String, Object>> validateA2uiData(Object data) {
        return FieldSupport.validateObjectOrNull(data,
            "a2ui_template.data must be a JSON object or null");
    }

    /**
     * Only 0.8 is allowed. Empty values fall back to the default version.
     *
     * @param raw raw value (any type, {@code str()}-converted like Python)
     * @return the normalized version
     * @throws IllegalArgumentException when the version is unsupported
     */
    public static String normalizeA2uiProtocolVersion(Object raw) {
        String value = FieldSupport.pyStr(raw).strip();
        if (value.isEmpty()) {
            value = DEFAULT_A2UI_PROTOCOL_VERSION;
        }
        if (!SUPPORTED_A2UI_PROTOCOL_VERSIONS.contains(value)) {
            throw new IllegalArgumentException(
                "a2ui_template.protocol_version must be one of "
                    + FieldSupport.pySortedList(SUPPORTED_A2UI_PROTOCOL_VERSIONS)
                    + ", got " + FieldSupport.pyRepr(value));
        }
        return value;
    }

    /**
     * Validates and normalizes the A2UI boolean switches (patch semantics: only present keys).
     *
     * @param payload request payload
     * @return normalized switches
     */
    public static Map<String, Boolean> normalizeA2uiSwitches(Map<String, ?> payload) {
        return normalizeA2uiSwitches(payload, false);
    }

    /**
     * Validates and normalizes the A2UI boolean switches.
     *
     * @param payload request payload
     * @param requireAll when true every switch must be present (create)
     * @return normalized switches in {@link #A2UI_BOOL_FIELDS} order
     * @throws IllegalArgumentException when a key is missing (requireAll) or not a boolean
     */
    public static Map<String, Boolean> normalizeA2uiSwitches(Map<String, ?> payload, boolean requireAll) {
        return FieldSupport.normalizeSwitches(payload, A2UI_BOOL_FIELDS, "a2ui_template", requireAll);
    }
}
