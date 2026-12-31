/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.AbilityManager.ExecutionResult;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.rails.security.AgentGuardConfig;
import com.openjiuwen.harness.rails.security.AgentGuardRail;
import com.openjiuwen.harness.rails.security.DefenseMode;
import com.openjiuwen.harness.rails.security.SecurityRail;
import com.openjiuwen.harness.security.HostGuard;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PAuthorizerRoute;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionData;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPushPublisher;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.ResponsePromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessStreamEventRail;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Builds real agents through {@link HarnessAgentFactory} and inspects what was wired.
 *
 * <p>The agents are never initialised, so no model request is made.
 */
class HarnessAgentFactoryTest {
    private static final ModelDefinition MODEL = new ModelDefinition("openai", "key", "http://localhost:1/v1",
            "test-model", true);

    @TempDir
    Path workspace;

    @Test
    void wiresTheBuiltInRailsInProductOrder() {
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            List<Class<?>> types = agent.getRails().stream().map(Object::getClass).toList();
            int prompt = types.indexOf(RuntimePromptRail.class);
            int response = types.indexOf(ResponsePromptRail.class);
            int events = types.indexOf(HarnessStreamEventRail.class);
            int sysop = types.indexOf(SysOperationRail.class);
            int skills = types.indexOf(SkillUseRail.class);
            int security = types.indexOf(SecurityRail.class);
            int permission = types.indexOf(HarnessPermissionRail.class);
            assertTrue(prompt >= 0 && response > prompt && events > response && sysop > events && skills > sysop
                    && security > skills && permission > security, "rail order: " + types);
        }
    }

    @Test
    void registersEveryFirstPartyToolWithTheAbilityManager() {
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            List<String> names = agent.getTools().keySet().stream().toList();
            assertTrue(names.contains("read_file"), "tools: " + names);
            assertTrue(names.contains("todo_create"), "tools: " + names);
            assertTrue(names.contains("memory_search"), "tools: " + names);
            assertTrue(names.contains("web_free_search"), "tools: " + names);
        }
    }

    @Test
    void theBashToolIsTheOneOfAgentCore() {
        // The runtime registers no tool named bash. The one the agent reaches is registered by the
        // sys-operation rail of agent-core and is the bash tool of agent-core, which refuses a prohibited
        // command itself; the two never compete for the name.
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            SysOperationRail sysOperation = agent.getRails().stream().filter(SysOperationRail.class::isInstance)
                    .map(SysOperationRail.class::cast).findFirst().orElseThrow();
            Tool bash = sysOperation.getTools().stream()
                    .filter(tool -> "bash".equals(tool.getCard().getName())).findFirst().orElseThrow();
            assertEquals("com.openjiuwen.harness.tools.shell.bash.BashTool", bash.getClass().getName());
            assertFalse(agent.getTools().containsKey("bash"), "tools: " + agent.getTools().keySet());
            assertFalse(agent.getTools().containsKey("process_status"), "tools: " + agent.getTools().keySet());
            assertFalse(agent.getTools().containsKey("process_stop"), "tools: " + agent.getTools().keySet());
        }
    }

    @Test
    void aCommandThatNamesNoDirectoryRunsInTheWorkspace() throws Exception {
        // The body of the bash tool runs on a shared worker thread, whose current directory is the start
        // directory of the process, not the workspace of the session. The runtime registers no command
        // tool of its own any more, so the one of agent-core must run a command in the workspace when the
        // call names no directory; otherwise an "ls" shows the agent the wrong files.
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            agent.ensureInitialized();
            ToolCall call = new ToolCall();
            call.setName("bash");
            call.setArguments("{\"command\":\"echo x > written-by-bash.txt\"}");

            List<ExecutionResult> results = agent.getAbilityManager().execute(call);

            assertEquals(1, results.size());
            assertTrue(String.valueOf(results.get(0).result()).contains("\"success\":true"),
                    "result: " + results.get(0).result());
            assertTrue(Files.exists(workspace.resolve("written-by-bash.txt")),
                    "the command did not run in " + workspace + ", result: " + results.get(0).result());
        }
    }

    @Test
    void build_attachingTheMcpServersFails_theToolsOfTheUnfinishedAgentAreReleased() {
        List<String> registered = new ArrayList<>();
        McpLease failing = new McpLease() {
            @Override
            public void attachTo(Object agent) {
                registered.add(scopedId((DeepAgent) agent));
                assertNotNull(Runner.resourceMgr().getTool(registered.get(0)));
                throw new McpUnavailableException(List.of("notes"));
            }

            @Override
            public void close() {
                // The caller owns the lease; the factory must not close it.
            }
        };

        assertThrows(McpUnavailableException.class, () -> HarnessAgentFactory.build(MODEL, workspace,
                HarnessOptions.builder().mcpLease(failing).build()));

        assertNull(Runner.resourceMgr().getTool(registered.get(0)));
    }

    @Test
    void eachAgentOwnsAPrivateToolScope() {
        try (DeepAgent first = HarnessAgentFactory.build(MODEL, workspace);
                DeepAgent second = HarnessAgentFactory.build(MODEL, workspace)) {
            String firstId = scopedId(first);
            String secondId = scopedId(second);
            assertNotEquals(firstId, secondId);
            assertTrue(firstId.startsWith("harness.instance."), firstId);
            assertTrue(secondId.startsWith("harness.instance."), secondId);
        }
    }

    @Test
    void explicitToolsReplaceTheDefaultToolSet() {
        Tool probe = new ProbeTool();
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, HarnessOptions.defaults(), List.of(probe))) {
            List<String> names = agent.getTools().keySet().stream().toList();
            // SkillUseRail is always wired, so core contributes skill_tool on top of the explicit tools.
            assertEquals(List.of("probe", "skill_tool"), names);
        }
    }

    @Test
    void anAdditionalRailOfAnExistingTypeIsNotDuplicated() {
        HarnessOptions options = HarnessOptions.builder().addRail(new SecurityRail()).build();
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, options)) {
            long securityRails = agent.getRails().stream().filter(rail -> rail instanceof SecurityRail).count();
            assertEquals(1L, securityRails);
        }
    }

    @Test
    void theAgentGuardRailSitsBetweenSecurityAndPermissionRails() {
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            List<Class<?>> types = agent.getRails().stream().map(Object::getClass).toList();
            int security = types.indexOf(SecurityRail.class);
            int guard = types.indexOf(AgentGuardRail.class);
            int permission = types.indexOf(HarnessPermissionRail.class);
            assertTrue(guard > security && permission > guard, "rail order: " + types);
        }
    }

    @Test
    void theAgentGuardRailTreatsTheWebSearchToolAsOutbound() {
        // Without this the search tool is not inspected, and a query that carries a secret leaves unnoticed.
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            AgentGuardRail guard = agent.getRails().stream().filter(AgentGuardRail.class::isInstance)
                    .map(AgentGuardRail.class::cast).findFirst().orElseThrow();
            assertTrue(guard.getConfig().getOutboundTools().contains("web_free_search"),
                    "outbound tools: " + guard.getConfig().getOutboundTools());
        }
    }

    @Test
    void everyAgentOwnsItsAgentGuardRail() {
        // The rail remembers the scripts it has seen and the secrets it has observed; sharing one rail
        // would carry what one conversation saw over to another.
        try (DeepAgent first = HarnessAgentFactory.build(MODEL, workspace);
                DeepAgent second = HarnessAgentFactory.build(MODEL, workspace)) {
            assertNotEquals(guardOf(first), guardOf(second));
        }
    }

    @Test
    void theObserveModeLeavesEveryDefenseDetectingButNoneBlocking() {
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace,
                HarnessOptions.builder().agentGuardMode("observe").build())) {
            AgentGuardConfig config = guardOf(agent).getConfig();
            // The five defense ids of the rail; its constants are package private in agent-core.
            for (String defense : List.of("prompt_injection_direct", "script_provenance", "exfiltration_guard",
                    "secret_redaction", "prompt_guard_injection")) {
                assertEquals(DefenseMode.OBSERVE, config.mode(defense), defense);
            }
        }
    }

    @Test
    void theOffModeLeavesTheAgentGuardRailOut() {
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace,
                HarnessOptions.builder().agentGuardMode("off").build())) {
            assertTrue(agent.getRails().stream().noneMatch(AgentGuardRail.class::isInstance),
                    "rails: " + agent.getRails());
        }
    }

    @Test
    void anUnknownAgentGuardModeIsRejectedWhenTheOptionsAreBuilt() {
        // The rail itself reads an unknown value as enforce, so the mistake must be caught before it.
        assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder().agentGuardMode("strict").build());
    }

    @Test
    void aPermissionPolicyProviderNamesTheInterceptedTools() {
        HarnessOptions options = HarnessOptions.builder()
                .permissionPolicyFactory(
                        sessionId -> Map.of("enabled", true, "tools", Map.of("a_restricted_tool", "ask")))
                .build();
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, options)) {
            HarnessPermissionRail rail = agent.getRails().stream().filter(HarnessPermissionRail.class::isInstance)
                    .map(HarnessPermissionRail.class::cast).findFirst().orElseThrow();
            assertTrue(rail.getTools().contains("a_restricted_tool"), "intercepted: " + rail.getTools());
            assertTrue(rail.getTools().contains("bash"), "intercepted: " + rail.getTools());
        }
    }

    @Test
    void aHostGuardFactoryOfTheOptionsIsGivenToThePermissionRail() {
        // The guard is asked for once when the agent is built, and the rail asks it on every shell call.
        boolean[] asked = {false};
        HarnessOptions options = HarnessOptions.builder()
                .permissionPolicyFactory(sessionId -> Map.of("enabled", true, "tools", Map.of("bash", "allow")))
                .hostGuardFactory(() -> {
                    asked[0] = true;
                    return new HostGuard(() -> Set.of(4242L), () -> "java");
                })
                .build();
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, options)) {
            HarnessPermissionRail rail = agent.getRails().stream().filter(HarnessPermissionRail.class::isInstance)
                    .map(HarnessPermissionRail.class::cast).findFirst().orElseThrow();

            assertTrue(asked[0], "the factory was not asked");
            ToolCall call = new ToolCall("call-1", "function", "bash", "{\"command\":\"kill 4242\"}", 0);
            ToolCallInputs inputs = new ToolCallInputs();
            inputs.setToolCall(call);
            inputs.setToolName("bash");
            inputs.setToolArgs(Map.of("command", "kill 4242"));
            AgentCallbackContext refused = AgentCallbackContext.builder().inputs(inputs).build();
            rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(refused).toCompletableFuture().join();
            assertTrue(Boolean.TRUE.equals(refused.getExtra().get("_skip_tool")), "the guard was not asked");
        }
    }

    @Test
    void theIntentToolAsksThePermissionRailOfItsOwnAgent() throws Exception {
        // The tool is built before the rails, so the rail it asks can only be the one of the same agent.
        List<A4PPushPublisher.PushMessage> pushes = new ArrayList<>();
        A4PRuntime runtime = new A4PRuntime(workspace, Clock.systemUTC(), message -> {
            pushes.add(message);
            return true;
        });
        runtime.setGlobalConfig(true, Map.of());
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "manual"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        runtime.activate(new A4PExecutionData("req1", "s1", "web", "agent", metadata,
                new A4PAuthorizerRoute("s1", "default", "agent", "default", ""), "u1"));
        Map<String, Object> inputs = Map.of("actions",
                List.of(Map.of("name", "bash", "params", Map.of("command", "pwd"))));

        // Given the built-in policy, whose pwd rule allows the command.
        Map<?, ?> allowed = invokeIntentTool(HarnessOptions.builder().a4pRuntime(runtime).build(), runtime, inputs);

        assertEquals(true, allowed.get("ok"));
        assertEquals(false, allowed.get("authorizationRequired"));
        assertEquals(List.of(Map.of("name", "bash", "params", Map.of("command", "pwd"))),
                allowed.get("permittedActions"));

        // Given the policy of an instance that denies the shell tool: the same request is refused without a card.
        Map<?, ?> denied = invokeIntentTool(HarnessOptions.builder().a4pRuntime(runtime).permissionPolicyFactory(
                sessionId -> Map.of("enabled", true, "tools", Map.of("bash", "deny"))).build(), runtime, inputs);

        assertEquals(false, denied.get("ok"));
        assertEquals("A4P_ACTION_POLICY_DENIED", denied.get("code"));
        assertEquals(1, ((List<?>) denied.get("deniedActions")).size());
        assertTrue(pushes.isEmpty(), "no action reached the user: " + pushes);
        runtime.release("s1", "req1");
    }

    /**
     * Builds an agent with the options and calls its intent authorization tool in the given session.
     *
     * @param options options of the agent
     * @param runtime the A4P runtime the options name
     * @param inputs arguments of the tool
     * @return the answer of the tool
     * @throws Exception when the tool cannot be built or called
     */
    private Map<?, ?> invokeIntentTool(HarnessOptions options, A4PRuntime runtime,
            Map<String, Object> inputs) throws Exception {
        AgentSessionApi session = new AgentSessionApi() {
            @Override
            public String getSessionId() {
                return "s1";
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
                return List.<Object>of().iterator();
            }
        };
        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, "a4p-intent-tool-test");
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((failedThread, failure) -> {
                    });
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, options)) {
            Tool intentTool = agent.getTools().get(A4PRuntime.INTENT_TOOL_NAME);
            assertNotNull(intentTool, "tools: " + agent.getTools().keySet());
            // Without a bound rail the tool would wait for a user who is not there, hence the deadline.
            Future<Object> answer = executor.submit(() -> intentTool.invoke(inputs, Map.of("session", session)));
            return (Map<?, ?>) answer.get(5, TimeUnit.SECONDS);
        } finally {
            runtime.cancelAllPending("test finished", "A4P_AUTHORIZATION_CANCELLED");
            executor.shutdownNow();
        }
    }

    private static AgentGuardRail guardOf(DeepAgent agent) {
        return agent.getRails().stream().filter(AgentGuardRail.class::isInstance).map(AgentGuardRail.class::cast)
                .findFirst().orElseThrow();
    }

    @Test
    void anAdditionalRailOfANewTypeIsAppendedAfterTheBuiltInOnes() {
        DeepAgentRail marker = new DeepAgentRail() {
        };
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, HarnessOptions.builder()
                .addRail(marker).build())) {
            List<DeepAgentRail> rails = agent.getRails();
            assertTrue(rails.indexOf(marker) > indexOfType(rails, HarnessPermissionRail.class),
                    "marker must follow the built-in rails: " + rails);
        }
    }

    private static int indexOfType(List<DeepAgentRail> rails, Class<?> type) {
        for (int i = 0; i < rails.size(); i++) {
            if (type.isInstance(rails.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** A minimal tool whose only purpose is to be visible under a known name. */
    private static final class ProbeTool extends Tool {
        ProbeTool() {
            super(new ToolCard("probe", "probe", "a probe tool"));
        }

        @Override
        public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return "probe";
        }
    }

    private static String scopedId(DeepAgent agent) {
        return agent.getRegisteredTools().stream().filter(Tool.class::isInstance).map(Tool.class::cast)
                .map(tool -> tool.getCard().getId()).findFirst().orElseThrow();
    }
}
