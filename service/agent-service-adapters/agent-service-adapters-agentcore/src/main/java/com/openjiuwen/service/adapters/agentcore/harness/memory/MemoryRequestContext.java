/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.openjiuwen.service.adapters.common.memory.MemoryScope;

import java.util.Map;
import java.util.Optional;

/**
 * Carries the trusted request identity from the server into the memory adapter
 * without coupling the common {@code MemoryStore} SPI to the E2A protocol.
 *
 * @since 0.1.0
 */
public final class MemoryRequestContext {
    /**
     * Metadata key carrying the checked tenant memory scope.
     */
    public static final String METADATA_KEY = "agent_memory_scope";

    /**
     * Metadata key marking a personal installation scope.
     */
    public static final String PERSONAL_KEY = "agent_memory_scope_personal";

    private MemoryRequestContext() {
    }

    /**
     * Attaches a checked tenant scope to request metadata.
     *
     * @param metadata mutable request metadata
     * @param options checked tenant scope
     */
    public static void attach(Map<String, Object> metadata, TenantMemoryOptions options) {
        if (metadata == null || options == null) {
            return;
        }
        metadata.put(METADATA_KEY, Map.copyOf(options.toWireScope()));
    }

    /**
     * Attaches a personal installation scope, preserving the literal {@code default} project space.
     *
     * @param metadata mutable request metadata
     * @param options checked personal scope
     */
    public static void attachPersonal(Map<String, Object> metadata, TenantMemoryOptions options) {
        if (metadata == null || options == null) {
            return;
        }
        metadata.put(METADATA_KEY, Map.copyOf(options.toWireScope()));
        metadata.put(PERSONAL_KEY, Boolean.TRUE);
    }

    /**
     * Creates metadata containing a checked tenant scope.
     *
     * @param options checked tenant scope
     * @return immutable metadata carrier
     */
    public static Map<String, Object> carrier(TenantMemoryOptions options) {
        if (options == null) {
            return java.util.Collections.emptyMap();
        }
        return Map.of(METADATA_KEY, Map.copyOf(options.toWireScope()));
    }

    /**
     * Carries a personal scope plus the marker that lets it round-trip the literal default project space.
     *
     * @param options checked personal scope
     * @return immutable metadata carrier
     */
    public static Map<String, Object> personalCarrier(TenantMemoryOptions options) {
        if (options == null) {
            return java.util.Collections.emptyMap();
        }
        Map<String, Object> carrier = new java.util.LinkedHashMap<>();
        carrier.put(METADATA_KEY, Map.copyOf(options.toWireScope()));
        carrier.put(PERSONAL_KEY, Boolean.TRUE);
        return Map.copyOf(carrier);
    }

    /**
     * Returns whether metadata marks a personal installation scope.
     *
     * @param metadata request metadata
     * @return true when the personal marker is present
     */
    public static boolean isPersonal(Map<String, Object> metadata) {
        return metadata != null && Boolean.TRUE.equals(metadata.get(PERSONAL_KEY));
    }

    /**
     * Resolves a checked tenant scope from trusted request metadata.
     *
     * @param metadata request metadata
     * @return resolved scope, or an empty optional when absent
     */
    public static Optional<TenantMemoryOptions> resolve(Map<String, Object> metadata) {
        if (metadata == null || !(metadata.get(METADATA_KEY) instanceof Map<?, ?> raw)) {
            return Optional.empty();
        }
        if (Boolean.TRUE.equals(metadata.get(PERSONAL_KEY))) {
            return Optional.of(TenantMemoryOptions.personal(
                    text(raw.get("org")),
                    text(raw.get("space")),
                    text(raw.get("user")),
                    text(raw.get("agent")),
                    text(raw.get("session"))
            ));
        }
        return Optional.of(TenantMemoryOptions.from(
                text(raw.get("org")),
                text(raw.get("space")),
                text(raw.get("user")),
                text(raw.get("agent")),
                text(raw.get("session"))
        ));
    }

    /**
     * Converts a checked tenant scope to the common memory scope type.
     *
     * @param options checked tenant options, or {@code null} when absent
     * @param fallback fallback scope
     * @return converted memory scope
     */
    public static MemoryScope toMemoryScope(TenantMemoryOptions options, MemoryScope fallback) {
        MemoryScope source = fallback == null ? MemoryScope.empty() : fallback;
        if (options == null) {
            return source;
        }
        return new MemoryScope(
                options.user(),
                options.agent(),
                options.session(),
                options.space()
        );
    }

    /**
     * Converts an optional trusted tenant scope to the common memory scope type.
     *
     * @param options checked tenant options, empty when absent
     * @param fallback fallback scope
     * @return converted memory scope
     */
    public static MemoryScope toMemoryScope(Optional<TenantMemoryOptions> options, MemoryScope fallback) {
        MemoryScope source = fallback == null ? MemoryScope.empty() : fallback;
        return options.map(option -> toMemoryScope(option, source)).orElse(source);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
