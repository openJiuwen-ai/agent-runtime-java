/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.PermissionResult;
import com.openjiuwen.service.adapters.agentcore.harness.tools.CommandRiskClassifier;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Permission rail that honors resumed approval answers before re-evaluating policy.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent} package,
 * where it is named {@code SwarmPermissionRail} and reads the live {@code Config} singleton. Phase 1 reads the
 * built-in policy from {@code harness/harness-permissions.yaml} on the classpath instead; the private
 * repository's permission persistence and RPC are not migrated.
 */
public final class HarnessPermissionRail extends BaseInterruptRail {
    /** Tool name the private repository's external-script tools use; intercepted defensively, never registered. */
    public static final String EXTERNAL_SCRIPT_TOOL = "run_external_script";
    /** Name of the sandboxed shell tool. */
    public static final String COMMAND_TOOL = "bash";
    /** Classpath location of the built-in policy. */
    static final String DEFAULT_POLICY_RESOURCE = "/harness/harness-permissions.yaml";
    private static final String DEFAULT_POLICY_KEY = "permissions";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private final Supplier<Map<String, Object>> permissionsSupplier;
    private final Path workspaceRoot;

    /** Create a rail with an explicit policy snapshot. */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot) {
        super(interceptedTools(permissions));
        Map<String, Object> normalized = permissions == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(permissions);
        Map<String, Object> snapshot = Map.copyOf(normalized);
        this.permissionsSupplier = () -> snapshot;
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
    }

    /** Create a rail that applies the built-in policy for one workspace. */
    public HarnessPermissionRail(Path workspaceRoot) {
        this(builtInPermissions(), workspaceRoot);
    }

    /** Load the built-in policy from the classpath. */
    public static Map<String, Object> builtInPermissions() {
        try (InputStream stream = HarnessPermissionRail.class.getResourceAsStream(DEFAULT_POLICY_RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("built-in permission policy is missing: " + DEFAULT_POLICY_RESOURCE);
            }
            Map<String, Object> document = YAML.readValue(stream, new TypeReference<Map<String, Object>>() { });
            Object permissions = document.get(DEFAULT_POLICY_KEY);
            if (!(permissions instanceof Map<?, ?> values)) {
                throw new IllegalStateException("built-in permission policy has no " + DEFAULT_POLICY_KEY + " section");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            values.forEach((key, value) -> result.put(String.valueOf(key), value));
            result.putIfAbsent("enabled", true);
            return Map.copyOf(result);
        } catch (IOException error) {
            throw new IllegalStateException("built-in permission policy cannot be read", error);
        }
    }

    @Override
    public void beforeToolCall(CallbackContext ctx) {
        // The DeepAgentRail adapter translates the runtime AgentCallbackContext into this CallbackContext
        // (tool_call/tool_name/tool_args/tool_result/tool_msg + extra entries) and copies back extra values and
        // tool-input rewrites after the hook returns, mirroring Python's interrupt_base.before_tool_call.
        if (ctx == null) {
            return;
        }
        Object toolNameObj = ctx.get("tool_name");
        String toolName = toolNameObj == null ? "" : String.valueOf(toolNameObj);
        if (toolName.isEmpty() || !getTools().contains(toolName)) {
            return;
        }
        Object userInput = ctx.get(InterruptConstants.RESUME_USER_INPUT_KEY);
        Map<String, Object> arguments = toolArguments(ctx.get("tool_args"));
        if (COMMAND_TOOL.equals(toolName)) {
            String prohibited = CommandRiskClassifier.prohibitedReason(String.valueOf(
                    arguments.getOrDefault("command", "")));
            if (!prohibited.isEmpty()) {
                rejectWith(ctx, toolName, prohibited);
                return;
            }
        }
        if (userInput instanceof InteractiveInput interactive) {
            userInput = interactive.getUserInputs();
        }
        if (userInput instanceof Map<?, ?> answers) {
            Object call = ctx.get("tool_call");
            userInput = call instanceof ToolCall toolCall ? answers.get(toolCall.getId()) : null;
        }
        if (rejected(userInput)) {
            rejectWith(ctx, toolName, "Rejected by user");
            return;
        }
        Map<String, Object> permissions = permissionsSupplier.get();
        if (Boolean.TRUE.equals(permissions.get("enabled"))) {
            PermissionResult result = permissionEngine(permissions).checkPermission(toolName, arguments);
            List<String> commandRisks = COMMAND_TOOL.equals(toolName)
                    ? CommandRiskClassifier.labels(arguments) : List.of();
            if (!commandRisks.isEmpty() && result.getPermission() == PermissionLevel.ALLOW) {
                result = new PermissionResult(PermissionLevel.ASK,
                        "command-risk:" + String.join(",", commandRisks), null);
            }
            if (result.getPermission() == PermissionLevel.ALLOW) {
                return;
            }
            if (result.getPermission() == PermissionLevel.DENY) {
                rejectWith(ctx, toolName, "Permission denied for tool: " + toolName);
                return;
            }
            if (userInput != null && approved(userInput)) {
                return;
            }
            // agent-core logs callback exceptions and continues, so the interruption is expressed as a skipped
            // tool result; no side effect can run.
            ctx.put("_skip_tool", true);
            ctx.put("tool_result", new ToolInterruptException(
                    buildInterruptRequest(toolName, result.getMatchedRule(), commandRisks),
                    ctx.get("tool_call") instanceof ToolCall call ? call : null));
        }
    }

    private static void rejectWith(CallbackContext ctx, String toolName, String message) {
        ctx.reject(message);
        Map<String, Object> result = Map.of("success", false,
                "error", Map.of("code", "PERMISSION_DENIED", "message", message));
        ctx.put("tool_result", result);
        if (ctx.get("tool_call") instanceof ToolCall call) {
            ctx.put("tool_msg", new ToolMessage(HarnessJson.stringify(result), call.getId(), toolName));
        }
    }

    private InterruptRequest buildInterruptRequest(String toolName, String matchedRule, List<String> commandRisks) {
        Map<String, Object> interruptContext = new LinkedHashMap<>();
        interruptContext.put("source", "permission_interrupt");
        interruptContext.put("tool_name", toolName);
        interruptContext.put("matched_rule", matchedRule == null ? "" : matchedRule);
        interruptContext.put("risk_categories", commandRisks);
        InterruptRequest request = new InterruptRequest();
        request.setMessage("Permission approval required for tool: " + toolName);
        request.putExtraField("context", interruptContext);
        return request;
    }

    private static Collection<String> interceptedTools(Map<String, Object> permissions) {
        Set<String> names = new LinkedHashSet<>();
        names.add(EXTERNAL_SCRIPT_TOOL);
        names.add(COMMAND_TOOL);
        if (permissions != null && Boolean.TRUE.equals(permissions.get("enabled"))
                && permissions.get("tools") instanceof Map<?, ?> tools) {
            tools.keySet().stream().map(String::valueOf).filter(name -> !name.isBlank()).forEach(names::add);
        }
        return names;
    }

    private static Map<String, Object> toolArguments(Object rawArguments) {
        if (rawArguments instanceof Map<?, ?> values) {
            return stringKeyMap(values);
        }
        if (rawArguments instanceof String json && !json.isBlank()) {
            try {
                Map<?, ?> values = MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { });
                return stringKeyMap(values);
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private static Map<String, Object> stringKeyMap(Map<?, ?> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        values.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static boolean approved(Object value) {
        if (value instanceof Boolean decision) {
            return decision;
        }
        String normalized = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return Set.of("true", "yes", "approve", "allow", "approved", "允许", "同意").contains(normalized);
    }

    private static boolean rejected(Object value) {
        if (value instanceof Boolean decision) {
            return !decision;
        }
        return value instanceof String text && Set.of("false", "no", "reject", "deny", "denied",
                "拒绝", "不同意").contains(text.strip().toLowerCase(Locale.ROOT));
    }

    private PermissionEngine permissionEngine(Map<String, Object> permissions) {
        String scopedRoot = CwdContext.getTenantRoot();
        Path root = scopedRoot == null || scopedRoot.isBlank()
                ? workspaceRoot : Path.of(scopedRoot).toAbsolutePath().normalize();
        return new PermissionEngine(permissions, null, null, root, null);
    }
}
