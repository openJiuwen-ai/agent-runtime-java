/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Shared schema, result and invocation-context helpers for the harness-owned tools.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 */
final class ToolSupport {

    private static final Pattern SAFE_SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    private ToolSupport() {
    }

    static LocalFunction function(String id, String name, String description, Map<String, Object> schema,
            java.util.function.Function<Map<String, Object>, Object> function) {
        return new LocalFunction(card(id, name, description, schema), function);
    }

    static LocalFunction contextFunction(String id, String name, String description, Map<String, Object> schema,
            LocalFunction.ContextFunction function) {
        return new LocalFunction(card(id, name, description, schema), function);
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required == null ? List.of() : required);
        schema.put("additionalProperties", false);
        return schema;
    }

    static Map<String, Object> stringProperty(String description) {
        return Map.of("type", "string", "description", description);
    }

    static Map<String, Object> integerProperty(String description, int minimum, int maximum) {
        return Map.of("type", "integer", "description", description, "minimum", minimum, "maximum", maximum);
    }

    static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    static int integer(Object value, int fallback, int minimum, int maximum) {
        int parsed = value instanceof Number number ? number.intValue()
                : value == null ? fallback : Integer.parseInt(String.valueOf(value));
        return Math.max(minimum, Math.min(maximum, parsed));
    }

    /**
     * Read the session id from the invocation context.
     *
     * @param kwargs the invocation keyword arguments that carry the agent session
     * @return a session id that is safe to use as a path segment
     * @throws IllegalArgumentException when the session id is missing or not a safe path segment
     */
    static String sessionId(Map<String, Object> kwargs) {
        Object value = kwargs == null ? null : kwargs.get("session");
        String sessionId = value instanceof AgentSessionApi session ? session.getSessionId() : "default";
        if (sessionId == null || !SAFE_SESSION_ID.matcher(sessionId).matches()
                || ".".equals(sessionId) || "..".equals(sessionId)) {
            throw new IllegalArgumentException("invalid tool session id");
        }
        return sessionId;
    }

    static Map<String, Object> result(ToolOutput output) {
        if (output == null) {
            return failure("TOOL_FAILED", "tool returned no result");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", output.isSuccess());
        if (output.getData() != null) {
            result.put("data", output.getData());
        }
        if (output.getError() != null && !output.getError().isBlank()) {
            result.put("error", Map.of("code", "TOOL_FAILED", "message", output.getError()));
        }
        return result;
    }

    static Map<String, Object> success(Object data) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("data", data);
        return result;
    }

    static Map<String, Object> failure(String code, String message) {
        return Map.of("success", false, "error", Map.of("code", code,
                "message", message == null || message.isBlank() ? "tool operation failed" : message));
    }

    private static ToolCard card(String id, String name, String description, Map<String, Object> schema) {
        return ToolCard.builder().id(id).name(name).description(description).inputParams(schema).build();
    }
}
