/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The rail that refuses a file write the workspace quota does not cover (port of the Python
 * {@code fs_quota_guard}, which wraps the write entry of the system operations).
 *
 * <p>The check runs when the write tool is invoked, which is after the permission rail has asked the user:
 * an approved write is still refused when the profile is full, the way Python's guard runs inside
 * {@code fs().write_file}. The refusal is the business error the agent reports; the write never starts.
 *
 * @since 2026-12-23
 */
public final class HarnessQuotaRail extends BaseInterruptRail {

    /** The tool the guard covers, the unified write entry of the system operations. */
    public static final String WRITE_TOOL = "write_file";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Decides whether one write may go ahead. */
    @FunctionalInterface
    public interface WriteCheck {
        /**
         * Checks one write.
         *
         * @param agentWorkspace the directory the agent works in, which the path of the write is relative to
         * @param arguments the arguments of the tool call, with the path and the content
         * @return the refusal detail, or {@code null} when the write fits
         */
        String refuse(Path agentWorkspace, Map<String, Object> arguments);
    }

    private final WriteCheck check;
    private final Path agentWorkspace;

    /**
     * Creates the guard for one agent.
     *
     * @param agentWorkspace the directory the agent works in
     * @param check the quota decision
     */
    public HarnessQuotaRail(Path agentWorkspace, WriteCheck check) {
        super(Set.of(WRITE_TOOL));
        this.check = check;
        this.agentWorkspace = agentWorkspace.toAbsolutePath().normalize();
    }

    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall, Object userInput) {
        String refusal = check.refuse(agentWorkspace, toolArguments(toolCall.getArguments()));
        if (refusal == null) {
            return approve();
        }
        return rejectWithMessage(toolCall, refusal);
    }

    private static RejectResult rejectWithMessage(ToolCall toolCall, String message) {
        Map<String, Object> result = Map.of("success", false,
                "error", Map.of("code", "WORKSPACE_QUOTA_EXCEEDED", "message", message));
        return new RejectResult(result, new ToolMessage(HarnessJson.stringify(result), toolCall.getId(),
                toolCall.getName()));
    }

    private static Map<String, Object> toolArguments(Object rawArguments) {
        if (rawArguments instanceof Map<?, ?> values) {
            Map<String, Object> arguments = new LinkedHashMap<>();
            values.forEach((key, value) -> arguments.put(String.valueOf(key), value));
            return arguments;
        }
        if (rawArguments instanceof String json && !json.isBlank()) {
            try {
                Map<String, Object> values = MAPPER.readValue(json,
                        new TypeReference<Map<String, Object>>() { });
                Map<String, Object> arguments = new LinkedHashMap<>();
                values.forEach((key, value) -> arguments.put(String.valueOf(key), value));
                return arguments;
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }
}
