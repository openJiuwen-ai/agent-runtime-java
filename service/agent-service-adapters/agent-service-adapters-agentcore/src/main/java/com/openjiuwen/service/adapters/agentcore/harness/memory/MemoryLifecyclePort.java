/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import java.util.Map;

/**
 * Harness-facing lifecycle port for request-scoped long-term memory.
 *
 * <p>It keeps the server independent of Agent Core's memory implementation while
 * allowing the adapter to use the governed memory provider selected at startup.</p>
 *
 * @since 0.1.0
 */
public interface MemoryLifecyclePort {
    /**
     * Returns whether a provider is configured and available.
     *
     * @return whether a provider is configured and available
     */
    boolean isAvailable();

    /**
     * Pre-fetches memory context for one turn.
     *
     * @param query user query
     * @param scope checked request scope
     * @return rendered context, empty when unavailable
     */
    String prefetch(String query, Map<String, Object> scope);

    /**
     * Writes the completed user/assistant turn.
     *
     * @param user      user text
     * @param assistant assistant text
     * @param scope     checked request scope
     */
    void syncTurn(String user, String assistant, Map<String, Object> scope);

    /**
     * Executes a tool call through the same provider and trusted scope as the
     * lifecycle hooks. The default keeps older ports source-compatible.
     *
     * @param toolName generic memory tool name
     * @param args     model-provided arguments
     * @param scope    checked request scope
     * @return JSON-shaped result
     */
    default Map<String, Object> executeTool(String toolName, Map<String, Object> args,
                                            Map<String, Object> scope) {
        return Map.of("success", false,
                "error", Map.of("code", "MEMORY_TOOL_UNSUPPORTED", "message", "memory tools are unavailable"));
    }

    /**
     * Lists the provider-agnostic memory tool schemas exposed to the model.
     * The default is empty so existing lifecycle implementations remain valid.
     *
     * @return tool schemas
     */
    default java.util.List<Map<String, Object>> toolSchemas() {
        return java.util.List.of();
    }
}
