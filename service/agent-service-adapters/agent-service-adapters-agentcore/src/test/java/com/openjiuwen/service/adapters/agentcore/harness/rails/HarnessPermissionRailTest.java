/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.harness.rails.CallbackContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the permission rail and the built-in policy it loads.
 */
class HarnessPermissionRailTest {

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
    void prohibitedShellCommandIsRejectedWithoutAsking() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        CallbackContext ctx = context("bash", Map.of("command", "sudo rm -rf /"), null);
        rail.beforeToolCall(ctx);
        assertTrue(ctx.isRejected());
        assertEquals("privilege escalation commands are disabled", ctx.getRejectionMessage());
        assertEquals("PERMISSION_DENIED", error(ctx).get("code"));
    }

    @Test
    void allowedShellRuleDoesNotInterrupt() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        CallbackContext ctx = context("bash", Map.of("command", "ls -la"), null);
        rail.beforeToolCall(ctx);
        assertFalse(ctx.isRejected());
        assertFalse(Boolean.TRUE.equals(ctx.get("_skip_tool")));
        assertEquals(null, ctx.get("tool_result"));
    }

    @Test
    void shellCommandNeedingApprovalInterruptsWithARiskContext() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        CallbackContext ctx = context("bash", Map.of("command", "rm -rf build"), null);
        rail.beforeToolCall(ctx);
        assertEquals(true, ctx.get("_skip_tool"));
        assertInstanceOf(ToolInterruptException.class, ctx.get("tool_result"));
        assertFalse(ctx.isRejected());
    }

    @Test
    void userRejectionWinsOverPolicy() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        CallbackContext ctx = context("bash", Map.of("command", "rm -rf build"), "no");
        rail.beforeToolCall(ctx);
        assertTrue(ctx.isRejected());
        assertEquals("Rejected by user", ctx.getRejectionMessage());
    }

    @Test
    void userApprovalLetsTheToolRun() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        CallbackContext ctx = context("bash", Map.of("command", "rm -rf build"), "approved");
        rail.beforeToolCall(ctx);
        assertFalse(ctx.isRejected());
        assertFalse(Boolean.TRUE.equals(ctx.get("_skip_tool")));
    }

    @Test
    void toolsOutsideThePolicyAreNotIntercepted() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        CallbackContext ctx = context("unknown_tool", Map.of("command", "sudo ls"), "no");
        rail.beforeToolCall(ctx);
        assertFalse(ctx.isRejected());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aDisabledPolicyLetsEveryToolThroughWithoutAsking() {
        // The full_access profile: the built-in policy with enabled set to false.
        Map<String, Object> disabled = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        disabled.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(disabled, root);

        // A command the enabled policy would stop for an approval now runs without asking.
        CallbackContext risky = context("bash", Map.of("command", "rm -rf build"), null);
        rail.beforeToolCall(risky);
        assertFalse(risky.isRejected());
        assertFalse(Boolean.TRUE.equals(risky.get("_skip_tool")));
        assertEquals(null, risky.get("tool_result"));

        // A write tool, which the enabled policy asks about through its rules, runs as well.
        CallbackContext write = context("write_file", Map.of("path", "out.txt"), null);
        rail.beforeToolCall(write);
        assertFalse(write.isRejected());
        assertFalse(Boolean.TRUE.equals(write.get("_skip_tool")));
    }

    @Test
    void aDisabledPolicyStillRejectsProhibitedShellCommands() {
        Map<String, Object> disabled = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        disabled.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(disabled, root);

        // The hard refusal is checked before the policy, so it does not depend on the policy being enabled.
        CallbackContext ctx = context("bash", Map.of("command", "sudo rm -rf /"), null);
        rail.beforeToolCall(ctx);
        assertTrue(ctx.isRejected());
        assertEquals("privilege escalation commands are disabled", ctx.getRejectionMessage());
    }

    private static CallbackContext context(String tool, Map<String, Object> arguments, Object userInput) {
        CallbackContext ctx = new CallbackContext(null, Map.of("tool_name", tool, "tool_args", arguments,
                "tool_call", new ToolCall("call-1", tool, "{}", tool, 0)));
        if (userInput != null) {
            ctx.put(InterruptConstants.RESUME_USER_INPUT_KEY, userInput);
        }
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(CallbackContext ctx) {
        Map<String, Object> result = (Map<String, Object>) ctx.get("tool_result");
        return (Map<String, Object>) result.get("error");
    }
}
