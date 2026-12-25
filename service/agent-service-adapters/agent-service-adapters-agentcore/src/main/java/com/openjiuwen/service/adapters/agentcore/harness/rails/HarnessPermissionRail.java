/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.harness.rails.interrupt.ApproveResult;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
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
 *
 * <p>The policy is applied in {@link #resolveInterrupt}, the hook the callback framework registers for this
 * rail. The {@code beforeToolCall(CallbackContext)} overload of {@link BaseInterruptRail} is never invoked for a
 * rail that inherits the typed overload, because {@code DeepAgentRail.getCallbacks()} only adapts the dynamic
 * overload when the typed one is not registered.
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

    /**
     * Create a rail with an explicit policy snapshot. A key whose value is {@code null} is left out of the
     * snapshot, as a policy read from JSON may carry one.
     *
     * @param permissions the policy body, in the shape of the built-in {@code harness-permissions.yaml}
     * @param workspaceRoot directory the agent works in
     */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot) {
        super(interceptedTools(permissions));
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (permissions != null) {
            permissions.forEach((key, value) -> {
                if (value != null) {
                    normalized.put(String.valueOf(key), value);
                }
            });
        }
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
    protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall, Object userInput) {
        // A user's rejection always wins over the policy, whatever the policy would decide.
        if (rejected(userInput)) {
            return reject("Rejected by user");
        }
        String prohibited = prohibitedReason(toolCall);
        if (!prohibited.isEmpty()) {
            // The hard refusal is checked before the policy, so it does not depend on the policy being enabled.
            return rejectWithMessage(toolCall, prohibited);
        }
        Map<String, Object> permissions = permissionsSupplier.get();
        if (!Boolean.TRUE.equals(permissions.get("enabled"))) {
            // The full_access profile: the policy is off, so no tool call is stopped for an approval.
            return approve();
        }
        Map<String, Object> arguments = toolArguments(toolCall.getArguments());
        PermissionResult result = permissionEngine(permissions).checkPermission(toolCall.getName(), arguments);
        List<String> commandRisks = COMMAND_TOOL.equals(toolCall.getName())
                ? CommandRiskClassifier.labels(arguments) : List.of();
        if (!commandRisks.isEmpty() && result.getPermission() == PermissionLevel.ALLOW) {
            result = new PermissionResult(PermissionLevel.ASK,
                    "command-risk:" + String.join(",", commandRisks), null);
        }
        if (result.getPermission() == PermissionLevel.ALLOW) {
            return approve();
        }
        if (result.getPermission() == PermissionLevel.DENY) {
            return rejectWithMessage(toolCall, "Permission denied for tool: " + toolCall.getName());
        }
        // ASK: the approval of the user lets the tool run, otherwise the call is paused until an answer arrives.
        if (approved(userInput)) {
            return approve();
        }
        return interrupt(buildInterruptRequest(toolCall.getName(), result.getMatchedRule(), commandRisks));
    }

    private static String prohibitedReason(ToolCall toolCall) {
        if (!COMMAND_TOOL.equals(toolCall.getName())) {
            return "";
        }
        return CommandRiskClassifier.prohibitedReason(String.valueOf(
                toolArguments(toolCall.getArguments()).getOrDefault("command", "")));
    }

    private static RejectResult rejectWithMessage(ToolCall toolCall, String message) {
        Map<String, Object> result = Map.of("success", false,
                "error", Map.of("code", "PERMISSION_DENIED", "message", message));
        return new RejectResult(result, new ToolMessage(HarnessJson.stringify(result), toolCall.getId(),
                toolCall.getName()));
    }

    private static InterruptRequest buildInterruptRequest(String toolName, String matchedRule, List<String> commandRisks) {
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
