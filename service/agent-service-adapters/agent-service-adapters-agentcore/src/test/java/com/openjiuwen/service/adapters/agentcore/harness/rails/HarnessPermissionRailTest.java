/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.harness.security.DeletionCountGuard;
import com.openjiuwen.harness.security.HostGuard;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallback;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.security.PermissionLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
    void aProhibitedShellCommandIsLeftToTheBashToolAndToThePolicy() {
        // The hard refusal of a prohibited command lives in the bash tool of agent-core, which refuses it
        // whatever this rail decides. The rail has no refusal of its own ahead of the policy any more, so a
        // prohibited command is handled like any other call: here the built-in policy asks for approval.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "sudo rm -rf /"));
        ToolInterruptException interrupt = interruptThrownBy(rail, ctx);
        assertEquals("Permission approval required for tool: bash", interrupt.getRequest().getMessage());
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
    void aDisabledPolicyLetsAProhibitedShellCommandThroughToTheBashTool() {
        // With the policy off this rail stops nothing. A prohibited command is still refused, by the bash tool
        // of agent-core when it is invoked; that refusal is verified in the tests of that tool.
        HarnessPermissionRail rail = disabledPolicyRail();
        AgentCallbackContext ctx = context("bash", Map.of("command", "sudo rm -rf /"));
        fire(rail, ctx);
        assertNull(ctx.getExtra().get("_skip_tool"), "the rail refused it");
    }

    @Test
    void aWrappedProhibitedCommandIsJudgedByTheRailLikeAnyOtherShellCall() {
        // The hard refusal of a prohibited command lives in the bash tool of agent-core now, which reads the
        // wrapping and refuses the command there. The rail has no such refusal of its own: it judges the outer
        // text like that of any shell call. A shell started with -c is not a form the rail refuses, so the policy
        // is asked, and here it asks for approval.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        for (String command : List.of("bash -c \"sudo apt-get install x\"",
                "bash -c 'systemctl stop nginx'", "bash -c \"rm -rf / --no-preserve-root\"")) {
            AgentCallbackContext ctx = context("bash", Map.of("command", command));
            ToolInterruptException interrupt = interruptThrownBy(rail, ctx);
            assertEquals("Permission approval required for tool: bash", interrupt.getRequest().getMessage(),
                    command);
        }
    }

    @Test
    void aSubstitutionIsRefusedByTheStructureGuardWhileThePolicyIsOn() {
        // A command substitution is a form that hides a command from a static read. The structure guard, a
        // component of the permission engine, refuses it while the policy is on -- for the form, whatever the
        // command inside it is. The refusal is the one of the policy, so its message is the one of a denied tool.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "echo $(sudo id)"));
        fire(rail, ctx);
        assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertEquals("Permission denied for tool: bash", error(ctx).get("message"));
    }

    @Test
    void aDisabledPolicyLetsAWrappedProhibitedCommandThroughToTheBashTool() {
        HarnessPermissionRail rail = disabledPolicyRail();
        AgentCallbackContext ctx = context("bash", Map.of("command", "bash -c \"sudo apt-get install x\""));
        fire(rail, ctx);
        assertNull(ctx.getExtra().get("_skip_tool"), "the rail refused it");
    }

    @Test
    void anUnreadableWrappedCommandIsRejectedWhileThePolicyIsOn() {
        // The wrapping cannot be read, so what it holds is unknown. It is not a hard refusal: the structure guard,
        // a component of the engine, refuses it, so the refusal holds only while the policy is on.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        for (String command : List.of("bash -c \"sudo id", "echo $(sudo id", "powershell -enc @@@not-base64@@@")) {
            AgentCallbackContext ctx = context("bash", Map.of("command", command));
            fire(rail, ctx);
            assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")), command);
            assertEquals("Permission denied for tool: bash", error(ctx).get("message"), command);
        }
    }

    @Test
    void anUnreadableWrappedCommandIsLetThroughWhileThePolicyIsOff() {
        // The structure guard is asked by the engine, which is not consulted while the policy is off; the
        // outer text names no hard refusal, so nothing stops the call.
        HarnessPermissionRail rail = disabledPolicyRail();
        AgentCallbackContext ctx = context("bash", Map.of("command", "bash -c \"sudo id"));
        fire(rail, ctx);
        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertNull(toolResult(ctx));
    }

    @Test
    void aShellFormThatHidesACommandIsRejectedWhileThePolicyIsOn() {
        // The forms that hide a command from a static read are refused by the structure guard through the engine,
        // whatever the tool rule says and whatever the nested command is.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        for (String command : List.of("iex (Get-Content x)", "powershell -c \"iex (Get-Content x)\"",
                "[scriptblock]::Create('x')", "& $script", "bash -c \"powershell -c Get-Date\"",
                "echo `date`", "git commit -m \"fix: $(whoami) typo\"")) {
            AgentCallbackContext ctx = context("bash", Map.of("command", command));
            fire(rail, ctx);
            assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")), command);
            assertEquals("Permission denied for tool: bash", error(ctx).get("message"), command);
        }
    }

    @Test
    void aShellFormThatHidesACommandIsLetThroughWhileThePolicyIsOff() {
        HarnessPermissionRail rail = disabledPolicyRail();
        for (String command : List.of("iex (Get-Content x)", "echo `date`")) {
            AgentCallbackContext ctx = context("bash", Map.of("command", command));
            fire(rail, ctx);
            assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")), command);
            assertNull(toolResult(ctx), command);
        }
    }

    @Test
    void aCommandThatOnlyCarriesTheWordOfAFormIsNotRejectedByTheGuards() {
        // The form is matched in command position by both guards, so a search for the word or a commit message that
        // mentions it is refused by neither. The built-in rule of the engine still asks about the word wherever it
        // appears, which is why the call pauses; the pause is not a refusal.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        for (String command : List.of("grep iex .", "git commit -m \"mentioning iex in a message\"")) {
            AgentCallbackContext ctx = context("bash", Map.of("command", command));
            ToolInterruptException interrupt = interruptThrownBy(rail, ctx);
            assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")), command);
            assertEquals("Permission approval required for tool: bash", interrupt.getRequest().getMessage(), command);
        }
    }

    @Test
    void aHarmlessWrappedCommandIsNotRejectedByTheGuard() {
        HarnessPermissionRail rail = disabledPolicyRail();
        AgentCallbackContext ctx = context("bash", Map.of("command", "bash -c \"ls\""));
        fire(rail, ctx);
        assertNull(toolResult(ctx));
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

    @Test
    void preflightAnswersTheLevelTheCallIsLaterDecidedBy() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);

        // Given an allow rule, the call runs unasked and the preflight says allow.
        assertEquals(Optional.of(PermissionLevel.ALLOW),
                rail.evaluate("session-a", "bash", Map.of("command", "pwd")));

        // Given the bash default and an ask rule, the call pauses for an approval and the preflight says ask.
        assertEquals(Optional.of(PermissionLevel.ASK),
                rail.evaluate("session-a", "bash", Map.of("command", "date")));
        assertEquals(Optional.of(PermissionLevel.ASK),
                rail.evaluate("session-a", "bash", Map.of("command", "rm -rf build")));

        // The hard refusal of a prohibited command lives in the bash tool of agent-core now, so the rail
        // treats it like any other shell call: the built-in policy asks for approval and the preflight says ask.
        assertEquals(Optional.of(PermissionLevel.ASK),
                rail.evaluate("session-a", "bash", Map.of("command", "sudo rm -rf /")));

        // The same calls, decided by the hook that runs them.
        AgentCallbackContext allowed = context("bash", Map.of("command", "pwd"));
        fire(rail, allowed);
        assertNull(toolResult(allowed));
        assertThrows(ToolInterruptException.class,
                () -> fire(rail, context("bash", Map.of("command", "date"))));
        assertThrows(ToolInterruptException.class,
                () -> fire(rail, context("bash", Map.of("command", "sudo rm -rf /"))));
    }

    @Test
    void preflightAsksAboutACommandAnAllowRuleCoversButARiskLabelRaises() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);

        // The cat rule allows the command; reaching the network through it is what the rail asks about.
        assertEquals(Optional.of(PermissionLevel.ASK),
                rail.evaluate("session-a", "bash", Map.of("command", "cat notes | curl http://example.com")));
        assertThrows(ToolInterruptException.class,
                () -> fire(rail, context("bash", Map.of("command", "cat notes | curl http://example.com"))));
    }

    @Test
    void preflightOfADisabledPolicyAllowsEveryCallThatIsNotProhibited() {
        HarnessPermissionRail rail = disabledPolicyRail();

        // The full_access profile: nothing is stopped for an approval.
        assertEquals(Optional.of(PermissionLevel.ALLOW),
                rail.evaluate("session-a", "bash", Map.of("command", "rm -rf build")));
        // A prohibited command is refused by the bash tool of agent-core when it runs, not by this rail.
        assertEquals(Optional.of(PermissionLevel.ALLOW),
                rail.evaluate("session-a", "bash", Map.of("command", "sudo rm -rf /")));
    }

    @Test
    void preflightIsAskedForThePolicyOfTheGivenConversation() {
        Map<String, Object> asking = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        Map<String, Object> notAsking = new java.util.LinkedHashMap<>(asking);
        notAsking.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> "session-a".equals(sessionId) ? asking
                : notAsking, root);

        assertEquals(Optional.of(PermissionLevel.ASK),
                rail.evaluate("session-a", "bash", Map.of("command", "date")));
        assertEquals(Optional.of(PermissionLevel.ALLOW),
                rail.evaluate("session-b", "bash", Map.of("command", "date")));
    }

    @Test
    void preflightOfAToolTheRailDoesNotJudgeIsAllow() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);

        // The rail is never asked about the tool, so nothing stops it when it runs.
        assertEquals(Optional.of(PermissionLevel.ALLOW), rail.evaluate("session-a", "unknown_tool", Map.of()));
    }

    @Test
    void aPreflightThatCannotReadThePolicyIsUnknown() {
        Map<String, Object> policy = HarnessPermissionRail.builtInPermissions();
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> {
            if (sessionId == null) {
                return policy;
            }
            throw new IllegalStateException("policy unreadable");
        }, root);

        // An evaluation that cannot be trusted must not answer with a level.
        assertEquals(Optional.empty(), rail.evaluate("session-a", "bash", Map.of("command", "date")));
    }

    private HarnessPermissionRail disabledPolicyRail() {
        Map<String, Object> disabled = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        disabled.put("enabled", false);
        return new HarnessPermissionRail(disabled, root);
    }

    @Test
    void aPolicyProviderIsAskedForThePolicyOfTheCallingConversation() {
        // One pooled agent serves several conversations, so the policy cannot be fixed when the rail is built.
        Map<String, Object> asking = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        Map<String, Object> notAsking = new java.util.LinkedHashMap<>(asking);
        notAsking.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> "session-a".equals(sessionId) ? asking
                : notAsking, root);

        AgentCallbackContext asked = withSession("session-a", context("bash", Map.of("command", "rm -rf build")));
        assertThrows(ToolInterruptException.class, () -> fire(rail, asked));

        AgentCallbackContext notAsked = withSession("session-b", context("bash", Map.of("command", "rm -rf build")));
        fire(rail, notAsked);
        assertFalse(Boolean.TRUE.equals(notAsked.getExtra().get("_skip_tool")));
        assertNull(toolResult(notAsked));
    }

    @Test
    void aPolicyProviderNamesTheToolsTheRailIntercepts() {
        Map<String, Object> policy = Map.of("enabled", true, "tools", Map.of("a_restricted_tool", "ask"));
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> policy, root);

        assertTrue(rail.getTools().contains("a_restricted_tool"), "intercepted: " + rail.getTools());
        // A tool outside every policy is left alone: the policy engine is not consulted for it.
        AgentCallbackContext ctx = withSession("session-a", context("unknown_tool", Map.of("command", "sudo ls")));
        fire(rail, ctx);
        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertNull(toolResult(ctx));
    }

    @Test
    void anInterruptCarriesTheDigestOfTheArgumentsAndNoFileAccess() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf build"));
        Map<String, Object> interruptContext = interruptContext(interruptThrownBy(rail, ctx).getRequest());

        String expected = HarnessPermissionRail.argumentsDigest(Map.of("command", "rm -rf build"));
        assertFalse(expected.isEmpty());
        assertEquals(expected, interruptContext.get(HarnessPermissionRail.ARGUMENTS_DIGEST_KEY));
        assertEquals(List.of(), interruptContext.get(HarnessPermissionRail.ASK_ACCESSES_KEY));
    }

    @Test
    void theArgumentsDigestDoesNotDependOnTheOrderOfTheKeys() {
        // The digest lets the instance tell whether the call that resumes is the call the user saw.
        String first = HarnessPermissionRail.argumentsDigest(Map.of("command", "date", "timeout", 30));
        String second = HarnessPermissionRail.argumentsDigest(Map.of("timeout", 30, "command", "date"));
        String asJson = HarnessPermissionRail.argumentsDigest("{\"timeout\":30,\"command\":\"date\"}");
        assertEquals(first, second);
        assertEquals(first, asJson);
        assertNotEquals(first, HarnessPermissionRail.argumentsDigest(Map.of("command", "date", "timeout", 60)));
    }

    @Test
    void theArgumentsDigestIsTheDigestOfTheReferenceImplementation() {
        // The digest is stored with a pending approval. These values were produced by the reference
        // implementation's approval_arguments_digest, so a call that paused there resumes here, and the
        // other way round. Sorted keys, ", " and ": " separators, and non-ASCII characters as escapes.
        Map<Map<String, Object>, String> expected = new java.util.LinkedHashMap<>();
        expected.put(Map.of("command", "rm -rf build"),
                "43ddc5e469614cf4cdbfe1146a65ea1da57d3582e814f24df265d9722578a933");
        expected.put(Map.of("command", "date", "timeout", 30),
                "889fbf822f4691fcd928a6df16601a5ea7b3e78e332e9375d74ed8c7e8cb5084");
        expected.put(Map.of("command", "echo '\u4f60\u597d'"),
                "c4dfdf2fa70337d7f20bf96686ca6f4d5660ef1fb36dbb57666007703d8294e3");
        expected.put(Map.of("path", "a.txt", "content", "line1\nline2\ttab"),
                "2fc6333801668bd4ecd0b67207632ac3557f71d5e7c4ff85f16b7dfda0ac87cc");
        expected.put(Map.of(), "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
        Map<String, Object> mixed = new java.util.LinkedHashMap<>();
        mixed.put("n", 1.5d);
        mixed.put("b", true);
        mixed.put("z", null);
        mixed.put("l", List.of(3, 1, Map.of("k", "v")));
        expected.put(mixed, "4143d3f12e60550d3802c79cffbfd0cee5669281b07e7c3aaf91dd02337f02f9");

        for (Map.Entry<Map<String, Object>, String> sample : expected.entrySet()) {
            assertEquals(sample.getValue(), HarnessPermissionRail.argumentsDigest(sample.getKey()),
                    "arguments " + sample.getKey());
        }
    }

    @Test
    void unreadableArgumentsAreDigestedAsNoArguments() {
        // Arguments that cannot be read carry nothing, the same as a call without arguments.
        String none = HarnessPermissionRail.argumentsDigest(Map.of());
        assertEquals(none, HarnessPermissionRail.argumentsDigest("not json"));
        assertEquals(none, HarnessPermissionRail.argumentsDigest(null));
    }

    @Test
    void theFourActionsResolveFromTheirAliases() {
        assertEquals(HarnessPermissionRail.ALLOW_ONCE, HarnessPermissionRail.resolveAction("Allow Once"));
        assertEquals(HarnessPermissionRail.ALLOW_ONCE, HarnessPermissionRail.resolveAction("allow-once"));
        assertEquals(HarnessPermissionRail.ALLOW_ONCE, HarnessPermissionRail.resolveAction("approve"));
        assertEquals(HarnessPermissionRail.SESSION_ALLOW, HarnessPermissionRail.resolveAction("session-allow"));
        assertEquals(HarnessPermissionRail.ALWAYS_ALLOW, HarnessPermissionRail.resolveAction("allow_always"));
        assertEquals(HarnessPermissionRail.REJECT, HarnessPermissionRail.resolveAction("reject_once"));
        assertEquals(HarnessPermissionRail.REJECT, HarnessPermissionRail.resolveAction(false));
        assertEquals(HarnessPermissionRail.ALLOW_ONCE, HarnessPermissionRail.resolveAction(true));
        assertNull(HarnessPermissionRail.resolveAction("maybe later"));
    }

    @Test
    void allowOnceLetsTheCallThroughWithoutRememberingTheDecision() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext resumed = resumedWith("allow_once");

        fire(rail, resumed);

        assertFalse(Boolean.TRUE.equals(resumed.getExtra().get("_skip_tool")));
        assertNull(toolResult(resumed));
        assertNull(resumed.getExtra().get(HarnessPermissionRail.REMEMBER_KEY));
    }

    @Test
    void sessionAllowPassesTheCallAndReportsTheDecision() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext resumed = resumedWith("session_allow");

        fire(rail, resumed);

        assertFalse(Boolean.TRUE.equals(resumed.getExtra().get("_skip_tool")));
        assertNull(toolResult(resumed));
        assertEquals(HarnessPermissionRail.SESSION_ALLOW, resumed.getExtra().get(HarnessPermissionRail.REMEMBER_KEY));
        assertEquals("bash", resumed.getExtra().get(HarnessPermissionRail.REMEMBER_TOOL_KEY));
    }

    @Test
    void alwaysAllowLetsTheCallThroughAndReportsTheDecisionToBeRemembered() {
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext resumed = resumedWith("always_allow");

        fire(rail, resumed);

        assertFalse(Boolean.TRUE.equals(resumed.getExtra().get("_skip_tool")));
        assertEquals(HarnessPermissionRail.ALWAYS_ALLOW, resumed.getExtra().get(HarnessPermissionRail.REMEMBER_KEY));
    }

    @Test
    void theSinkReceivesARememberedDecisionWithTheConversationAndTheTool() {
        List<HarnessOptions.RememberedPermission> reported = new java.util.ArrayList<>();
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> HarnessPermissionRail.builtInPermissions(),
                root, reported::add);
        AgentCallbackContext resumed = withSession("conversation-7", resumedWith("always_allow"));

        fire(rail, resumed);

        assertEquals(List.of(new HarnessOptions.RememberedPermission("conversation-7",
                HarnessPermissionRail.ALWAYS_ALLOW, "bash")), reported);
    }

    @Test
    void theSinkIsNotToldOfADecisionThatIsNotRemembered() {
        List<HarnessOptions.RememberedPermission> reported = new java.util.ArrayList<>();
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> HarnessPermissionRail.builtInPermissions(),
                root, reported::add);

        fire(rail, resumedWith("allow_once"));

        assertTrue(reported.isEmpty());
    }

    @Test
    void aFailingSinkDoesNotTurnAnAllowedCallIntoARefusedOne() {
        HarnessPermissionRail rail = new HarnessPermissionRail(sessionId -> HarnessPermissionRail.builtInPermissions(),
                root, remembered -> {
                    throw new IllegalStateException("disk full");
                });
        AgentCallbackContext resumed = resumedWith("session_allow");

        fire(rail, resumed);

        assertFalse(Boolean.TRUE.equals(resumed.getExtra().get("_skip_tool")));
        assertNull(toolResult(resumed));
        assertEquals(HarnessPermissionRail.SESSION_ALLOW, resumed.getExtra().get(HarnessPermissionRail.REMEMBER_KEY));
    }

    @Test
    void aRememberedDecisionIsReportedEvenWhenThePolicyIsOff() {
        // The answer of the user is honored before the policy is read, so it is also reported under full access.
        Map<String, Object> off = new java.util.LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        off.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(off, root);
        AgentCallbackContext resumed = resumedWith("session_allow");

        fire(rail, resumed);

        assertEquals(HarnessPermissionRail.SESSION_ALLOW, resumed.getExtra().get(HarnessPermissionRail.REMEMBER_KEY));
    }

    @Test
    void aRememberedDecisionIsAppliedToAProhibitedCommandAndTheBashToolStillRefusesIt() {
        // The rail has no refusal of its own any more, so the user's answer is applied as for any call. The
        // command is still refused: by the bash tool of agent-core when it is invoked, whatever was answered
        // here. That refusal is verified in the tests of that tool.
        HarnessPermissionRail rail = new HarnessPermissionRail(root);
        AgentCallbackContext resumed = resumedWith("always_allow");
        ToolCall call = assertInstanceOf(ToolCall.class,
                assertInstanceOf(ToolCallInputs.class, resumed.getInputs()).getToolCall());
        call.setArguments("{\"command\":\"sudo rm -rf /\"}");

        fire(rail, resumed);

        assertNull(resumed.getExtra().get("_skip_tool"), "the rail refused it");
        assertEquals("always_allow", resumed.getExtra().get(HarnessPermissionRail.REMEMBER_KEY));
    }

    @Test
    void batchDeletionAsksEvenWhenThePolicyAllowsTheTool() throws IOException {
        // The guard is asked by the engine whatever the policy says about the tool, so an allowed tool still pauses
        // when the call would remove many entries.
        Map<String, Object> allowing = allowingBash();
        HarnessPermissionRail rail = new HarnessPermissionRail(allowing, root);
        AgentCallbackContext ctx = context("bash", Map.of("command", removalOfManyEntries()));

        ToolInterruptException interrupt = interruptThrownBy(rail, ctx);

        assertEquals("Permission approval required for tool: bash", interrupt.getRequest().getMessage());

        // The policy allows the removal through its override and the rule of the guard follows the rule of the policy.
        assertEquals("tiered_policy:approval_overrides:approval_overrides[test_recursive_removal]|"
                + DeletionCountGuard.RULE, interruptContext(interrupt.getRequest()).get("matched_rule"));
    }

    @Test
    void batchDeletionBelowTheThresholdIsAllowedWhenThePolicyAllowsTheTool() throws IOException {
        Map<String, Object> allowing = allowingBash();
        HarnessPermissionRail rail = new HarnessPermissionRail(allowing, root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf " + manyEntries(3)));

        fire(rail, ctx);

        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
    }

    @Test
    void batchDeletionIsNotCountedWhenThePolicyIsOff() throws IOException {
        // The policy is read first. When it is off no call is stopped, so the guard is not reached.
        Map<String, Object> off = allowingBash();
        off.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(off, root);
        AgentCallbackContext ctx = context("bash", Map.of("command", removalOfManyEntries()));

        fire(rail, ctx);

        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
    }

    @Test
    void batchDeletionIsNotCountedWhenTheThresholdIsZero() throws IOException {
        // The threshold comes from the config the engine was built with, so a threshold of zero turns the guard off.
        Map<String, Object> allowing = allowingBash();
        Map<String, Object> softDelete = new LinkedHashMap<>();
        softDelete.put(DeletionCountGuard.CONFIG_THRESHOLD, 0);
        allowing.put(DeletionCountGuard.CONFIG_SECTION, softDelete);
        HarnessPermissionRail rail = new HarnessPermissionRail(allowing, root);
        AgentCallbackContext ctx = context("bash", Map.of("command", removalOfManyEntries()));

        fire(rail, ctx);

        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
    }

    @Test
    void aKillOfTheAgentProcessIsRejectedWhileThePolicyIsOn() {
        // The host guard is a component of the engine, so an allowed tool is still refused when the call would
        // terminate the process the agent runs in. The guard is given the set here so the test does not depend
        // on the process it runs in.
        Map<String, Object> allowing = allowingBash();
        HarnessPermissionRail rail = new HarnessPermissionRail(allowing, root,
                new HostGuard(() -> Set.of(4242L), () -> "java"));
        AgentCallbackContext ctx = context("bash", Map.of("command", "kill 4242"));

        fire(rail, ctx);

        assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertEquals("PERMISSION_DENIED", error(ctx).get("code"));
    }

    @Test
    void aKillOfTheAgentProcessIsNotRefusedWhileThePolicyIsOff() {
        // The policy is read first. When it is off no call is stopped, so the guard is not reached, as in the
        // reference implementation.
        Map<String, Object> off = allowingBash();
        off.put("enabled", false);
        HarnessPermissionRail rail = new HarnessPermissionRail(off, root,
                new HostGuard(() -> Set.of(4242L), () -> "java"));
        AgentCallbackContext ctx = context("bash", Map.of("command", "kill 4242"));

        fire(rail, ctx);

        assertFalse(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
    }

    @Test
    void aKillOfAnotherProcessIsLeftToThePolicy() {
        // The guard says nothing about a process outside its set, so the call gets the decision of the policy
        // alone: the built-in policy asks for every shell call, and the rule of the guard is not among the rules.
        Map<String, Object> allowing = allowingBash();
        HarnessPermissionRail rail = new HarnessPermissionRail(allowing, root,
                new HostGuard(() -> Set.of(4242L), () -> "java"));
        AgentCallbackContext ctx = context("bash", Map.of("command", "kill 99999"));

        ToolInterruptException interrupt = interruptThrownBy(rail, ctx);

        assertFalse(String.valueOf(interruptContext(interrupt.getRequest()).get("matched_rule"))
                .contains(HostGuard.RULE));
    }

    @Test
    void theGuardOfTheProcessTheRailRunsInProtectsThatProcess() {
        // Without a guard given, the rail builds the one of its own process.
        Map<String, Object> allowing = allowingBash();
        HarnessPermissionRail rail = new HarnessPermissionRail(allowing, root);
        AgentCallbackContext ctx = context("bash", Map.of("command", "kill " + ProcessHandle.current().pid()));

        fire(rail, ctx);

        assertTrue(Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")));
        assertEquals("PERMISSION_DENIED", error(ctx).get("code"));
    }

    private Map<String, Object> allowingBash() {
        // The built-in rule for a recursive removal is asked for before the tool rule is read, and it cannot be
        // removed from the config because it is loaded from the classpath. An approval override is the form a kept
        // answer takes, and it is honoured ahead of that rule, so the policy allows the removal and a pause can
        // only come from the guard.
        Map<String, Object> permissions = new LinkedHashMap<>(HarnessPermissionRail.builtInPermissions());
        Map<String, Object> override = new LinkedHashMap<>();
        override.put("id", "test_recursive_removal");
        override.put("tools", List.of("bash"));
        override.put("match_type", "command");
        override.put("pattern", "re:rm\\s+-rf\\s+");
        override.put("action", "allow");
        permissions.put("approval_overrides", List.of(override));
        return permissions;
    }

    private String removalOfManyEntries() throws IOException {
        return "rm -rf " + manyEntries(DeletionCountGuard.DEFAULT_THRESHOLD + 1);
    }

    private String manyEntries(int count) throws IOException {
        Path dir = root.resolve("entries");
        Files.createDirectories(dir);
        for (int i = 0; i < count; i++) {
            Files.createFile(dir.resolve("entry-" + i + ".txt"));
        }
        return dir.toString();
    }

    private AgentCallbackContext resumedWith(String action) {
        AgentCallbackContext ctx = context("bash", Map.of("command", "rm -rf build"));
        ctx.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL_ID, action));
        return ctx;
    }

    private static AgentCallbackContext withSession(String sessionId, AgentCallbackContext ctx) {
        return AgentCallbackContext.builder().inputs(ctx.getInputs()).extra(ctx.getExtra())
                .session(new NamedSession(sessionId)).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> interruptContext(
            com.openjiuwen.core.singleagent.interrupt.InterruptRequest request) {
        return (Map<String, Object>) request.getExtraFields().get("context");
    }

    /** A session that only knows its id, the one thing the rail asks of it. */
    private record NamedSession(String id) implements com.openjiuwen.core.session.AgentSessionApi {
        @Override
        public String getSessionId() {
            return id;
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> data) {
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public java.util.Iterator<Object> streamIterator() {
            return java.util.List.<Object>of().iterator();
        }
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
