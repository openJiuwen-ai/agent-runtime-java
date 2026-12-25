/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallback;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the permission rail and the built-in policy it loads.
 *
 * <p>Every decision test drives the callback the framework registers for {@link AgentCallbackEvent#BEFORE_TOOL_CALL},
 * which is the hook that runs for a registered rail. Driving {@code resolveInterrupt} directly would leave the
 * registration path uncovered, and that path is where the policy was once silently bypassed.
 */
class HarnessPermissionRailTest {

    private static final String CALL_ID = "call-1";

    @TempDir
    Path root;

    @Test
    void builtInPolicyLoadsFromTheClasspathWithPhaseOneToolsOnly() {
        Map<String, Object> permissions = HarnessPermissionRail.builtInPermissions();
        assertEquals(true, permissions.get("enabled"));
        @SuppressWarnings("unchecked")
        Map<String, Object> tools = (Map<String, Object>) permissions.get("tools");
        assertEquals("ask", tools.get("bash"));
        assertEquals("allow", tools.get("write_file"));
        assertEquals("allow", tools.get("send_file_to_user"));
        assertEquals("allow", tools.get("package_skill"));
        assertFalse(tools.containsKey("cron_create_job"));
        assertFalse(tools.containsKey("acp_chat"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) permissions.get("rules");
        assertEquals(21, rules.size());
        assertTrue(rules.stream().allMatch(rule -> List.of("bash").equals(rule.get("tools"))));
    }

    @Test
    void railInterceptsBashAndEveryConfiguredTool() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        assertTrue(rail.getTools().containsAll(List.of("bash", "write_file", "todo_create", "web_fetch_webpage")));
        assertTrue(rail.getTools().contains(HarnessPermissionRail.EXTERNAL_SCRIPT_TOOL));
    }

    @Test
    void frameworkRegistersTheTypedBeforeToolCallHook() {
        // The policy lives in the typed hook. When this registration disappears the rail stops evaluating tools
        // altogether, so the presence of the hook is what keeps the rail effective.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        assertNotNull(rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL));
    }

    @Test
    void prohibitedShellCommandIsRejectedWithoutAsking() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "sudo rm -rf /"));
        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(ctx).toCompletableFuture().join();
        assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertEquals("PERMISSION_DENIED", error(ctx).get("code"));
        assertEquals("privilege escalation commands are disabled", error(ctx).get("message"));
    }

    @Test
    void allowedShellRuleDoesNotInterrupt() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "ls -la"));
        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(ctx).toCompletableFuture().join();
        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertNull(toolResult(ctx));
    }

    @Test
    void shellCommandNeedingApprovalInterruptsWithARiskContext() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf build"));
        ToolInterruptException interrupt = interruptThrownBy(rail, ctx);
        assertEquals("Permission approval required for tool: bash", interrupt.getRequest().getMessage());
        @SuppressWarnings("unchecked")
        Map<String, Object> context = (Map<String, Object>) interrupt.getRequest().getExtraFields().get("context");
        assertEquals("permission_interrupt", context.get("source"));
        assertEquals("bash", context.get("tool_name"));
    }

    @Test
    void userRejectionWinsOverPolicy() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf build"));
        ctx.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL_ID, "no"));
        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(ctx).toCompletableFuture().join();
        assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        // A user rejection surfaces the bare reason; only a policy denial carries the structured error.
        assertEquals("Rejected by user", toolResult(ctx));
    }

    @Test
    void userApprovalLetsTheToolRun() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf build"));
        ctx.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL_ID, "approve"));
        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(ctx).toCompletableFuture().join();
        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertNull(toolResult(ctx));
    }

    @Test
    void answeringTheInterruptedCallWithApprovalDoesNotInterruptAgain() {
        // The regression this guards: the first call pauses, the gateway relays the approval, and the same call
        // is evaluated again with the answer. It must run now; asking again is the approval loop.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext first = context("bash", Map.of("command", "date"));
        assertThrows(ToolInterruptException.class,
                () -> fire(rail, first), "a command outside every allow rule must pause for an approval");

        AgentCallbackContext resumed = context("bash", Map.of("command", "date"));
        resumed.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL_ID, "approve"));
        fire(rail, resumed);
        assertFalse(Boolean.TRUE.equals(resumed.getExtra().get("_skip_tool")));
        assertNull(toolResult(resumed));
    }

    @Test
    void answeringTheInterruptedCallWithRejectionSettlesTheCallAsRejected() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext first = context("bash", Map.of("command", "date"));
        assertThrows(ToolInterruptException.class, () -> fire(rail, first));

        AgentCallbackContext resumed = context("bash", Map.of("command", "date"));
        resumed.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL_ID, "reject"));
        fire(rail, resumed);
        assertTrue(Boolean.TRUE.equals(resumed.getExtra().get("_skip_tool")));
        assertEquals("Rejected by user", toolResult(resumed));
    }

    @Test
    void toolsOutsideThePolicyAreNotIntercepted() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("unknown_tool", Map.of("command", "sudo ls"));
        ctx.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL_ID, "no"));
        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(ctx).toCompletableFuture().join();
        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
    }

    @Test
    void aDisabledPolicyLetsEveryToolThroughWithoutAsking() {
        // The full_access profile: the built-in policy with enabled set to false.
        HarnessPermissionRail rail = disabledPolicyRail();

        // A command the enabled policy would stop for an approval now runs without asking.
        AgentCallbackContext risky = context("bash", Map.of("command", "rm -rf build"));
        fire(rail, risky);
        assertFalse(Boolean.TRUE.equals(risky.getExtra().get("_skip_tool")));
        assertNull(toolResult(risky));

        // The date command, which the enabled policy asks about through the bash default, runs as well.
        AgentCallbackContext date = context("bash", Map.of("command", "date"));
        fire(rail, date);
        assertFalse(Boolean.TRUE.equals(date.getExtra().get("_skip_tool")));
        assertNull(toolResult(date));
    }

    @Test
    void aDisabledPolicyStillRejectsProhibitedShellCommands() {
        HarnessPermissionRail rail = disabledPolicyRail();

        // The hard refusal is checked before the policy, so it does not depend on the policy being enabled.
        AgentCallbackContext ctx = context("bash", Map.of("command", "sudo rm -rf /"));
        fire(rail, ctx);
        assertEquals("privilege escalation commands are disabled", error(ctx).get("message"));
    }

    @Test
    void anExternalPolicyWithNullValuesIsApplied() {
        // An enterprise policy template is read from JSON, where a key may hold null.
        Map<String, Object> external = new java.util.LinkedHashMap<>();
        external.put("enabled", true);
        external.put("defaults", Map.of("*", "allow"));
        external.put("tools", null);
        HarnessPermissionRail rail = new HarnessPermissionRail(external, root);

        // The external policy allows everything, so a command the built-in policy asks about runs unasked.
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf build"));
        fire(rail, ctx);
        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertNull(toolResult(ctx));
    }

    private HarnessPermissionRail disabledPolicyRail() {
        Map<String, Object> disabled = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        disabled.put("enabled", false);
        return new HarnessPermissionRail(disabled, root);
    }

    private static void fire(HarnessPermissionRail rail, AgentCallbackContext ctx) {
        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(ctx).toCompletableFuture().join();
    }

    private static ToolInterruptException interruptThrownBy(HarnessPermissionRail rail, AgentCallbackContext ctx) {
        // AgentRail unwraps the reflective invocation and rethrows the rail's RuntimeException as is.
        return assertThrows(ToolInterruptException.class, () -> fire(rail, ctx));
    }

    private static AgentCallbackContext context(String tool, Map<String, Object> arguments) {
        ToolCall call = new ToolCall(CALL_ID, "function", tool, argumentsJson(arguments), 0);
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName(tool);
        inputs.setToolArgs(arguments);
        return AgentCallbackContext.builder().inputs(inputs).build();
    }

    private static String argumentsJson(Map<String, Object> arguments) {
        try {
            return new ObjectMapper().writeValueAsString(arguments);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("test arguments are not serializable", error);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(AgentCallbackContext ctx) {
        Map<String, Object> result = (Map<String, Object>) toolResult(ctx);
        return (Map<String, Object>) result.get("error");
    }

    private static Object toolResult(AgentCallbackContext ctx) {
        return ((ToolCallInputs) ctx.getInputs()).getToolResult();
    }
}
