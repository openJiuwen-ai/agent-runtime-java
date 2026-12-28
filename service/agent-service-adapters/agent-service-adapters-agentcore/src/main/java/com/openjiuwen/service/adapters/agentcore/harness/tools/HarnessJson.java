/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Shared JSON helpers for the harness packages.
 *
 * <p>Migrated in reduced form from the private repository's {@code jiuwenswarm-common} module,
 * {@code common} package. Only the members the migrated tools and rails use are kept; the parse helpers
 * that wrapped failures in the private repository's exception type are not migrated.
 *
 * @since 2026-12-21
 */
public final class HarnessJson {
    /** The shared mapper instance. */
    public static final ObjectMapper MAPPER = new ObjectMapper();

    private HarnessJson() {
    }

    /**
     * Serialize a value to a JSON string.
     *
     * @param value the value to serialize
     * @return the JSON text
     * @throws IllegalStateException when the value cannot be serialized
     */
    public static String stringify(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("JSON serialization failed", error);
        }
    }
}
