/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Materializes the provider-neutral memory tool schemas bound to one
 * server-checked request scope.
 *
 * @since 0.1.0
 */
public final class ScopedMemoryToolProvider {
    private ScopedMemoryToolProvider() {
    }

    /**
     * Creates provider-neutral tools for one request scope.
     *
     * @param port scoped lifecycle port
     * @param idSuffix unique suffix for tool identifiers
     * @return created tools, or an empty list when the port has no schemas
     */
    public static List<Tool> create(MemoryLifecyclePort port, String idSuffix) {
        if (port == null || !port.isAvailable() || port.toolSchemas().isEmpty()) {
            return List.of();
        }
        List<Tool> tools = new ArrayList<>();
        for (Map<String, Object> schema : port.toolSchemas()) {
            if (schema == null || schema.get("name") == null || schema.get("parameters") == null) {
                continue;
            }
            String name = String.valueOf(schema.get("name"));
            ToolCard card = ToolCard.builder()
                    .id("external_memory_" + name + "_" + (idSuffix == null ? "" : idSuffix))
                    .name(name)
                    .description(String.valueOf(schema.getOrDefault("description", "")))
                    .inputParams(castMap(schema.get("parameters")))
                    .build();
            tools.add(new LocalFunction(card, inputs ->
                    port.executeTool(name, inputs == null ? Map.of() : inputs, Map.of())));
        }
        return List.copyOf(tools);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
