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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.runner.Runner;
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
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.ResponsePromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessStreamEventRail;
import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    void theCommandToolIsAbsentWithoutACommandRuntime() {
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace)) {
            List<String> names = agent.getTools().keySet().stream().toList();
            assertFalse(names.contains("bash"), "tools: " + names);
        }
    }

    @Test
    void aRuntimeFactoryReceivesTheWorkspaceAndItsRuntimeRegistersTheCommandTool() throws IOException {
        Path project = Files.createDirectories(workspace.resolve("projects/session-1"));
        List<Path> seen = new ArrayList<>();
        ManagedCommandRuntime[] created = new ManagedCommandRuntime[1];
        HarnessOptions options = HarnessOptions.builder().commandRuntimeFactory(directory -> {
            seen.add(directory);
            created[0] = new ManagedCommandRuntime(directory, Map.of());
            return created[0];
        }).build();

        DeepAgent agent;
        try (DeepAgent built = HarnessAgentFactory.build(MODEL, project, options)) {
            agent = built;
            List<String> names = built.getTools().keySet().stream().toList();
            assertTrue(names.contains("bash"), "tools: " + names);
            assertTrue(seen.contains(project.toAbsolutePath().normalize()), "factory saw: " + seen);
        } finally {
            if (created[0] != null) {
                created[0].close();
            }
        }
    }

    @Test
    void anExternalSandboxLeavesTheCommandToolsOutEvenWithARuntimeFactory() {
        // The switch only decides who holds the tool names: with a sandbox service connected the agent must
        // not register the command tools of this module, whatever runtime was offered.
        List<Path> seen = new ArrayList<>();
        HarnessOptions options = HarnessOptions.builder()
                .commandRuntimeFactory(directory -> {
                    seen.add(directory);
                    return new ManagedCommandRuntime(directory, Map.of());
                })
                .externalSandboxEnabled(true).build();

        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, options)) {
            List<String> names = agent.getTools().keySet().stream().toList();
            assertFalse(names.contains("bash"), "tools: " + names);
            assertFalse(names.contains("process_status"), "tools: " + names);
            assertFalse(names.contains("process_stop"), "tools: " + names);
        }
        assertTrue(seen.isEmpty(), "the factory was asked: " + seen);
    }

    @Test
    void anExternalSandboxLeavesTheCommandToolsOutEvenWithAFixedRuntime() {
        // A fixed runtime offered next to the switch is not registered either, and is left to its owner.
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(workspace, Map.of());
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace, HarnessOptions.builder()
                .commandRuntime(runtime).externalSandboxEnabled(true).build())) {
            List<String> names = agent.getTools().keySet().stream().toList();
            assertFalse(names.contains("bash"), "tools: " + names);
        } finally {
            runtime.close();
        }
    }

    @Test
    void aFixedRuntimeOfAnotherWorkspaceIsRejectedBeforeTheAgentIsBuilt() throws IOException {
        Path other = Files.createDirectories(workspace.resolve("elsewhere"));
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(other, Map.of());
        try {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> HarnessAgentFactory.build(MODEL, workspace, HarnessOptions.builder()
                            .commandRuntime(runtime).build()));

            // the message names both directories so the assembly mistake can be located
            assertTrue(error.getMessage().contains(other.toRealPath().toString()), error.getMessage());
            assertTrue(error.getMessage().contains(workspace.toRealPath().toString()), error.getMessage());
        } finally {
            runtime.close();
        }
    }

    @Test
    void aFixedRuntimeOfTheSameWorkspaceRegistersTheCommandTool() {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(workspace, Map.of());
        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, workspace,
                HarnessOptions.builder().commandRuntime(runtime).build())) {
            assertTrue(agent.getTools().containsKey("bash"), "tools: " + agent.getTools().keySet());
        } finally {
            runtime.close();
        }
    }

    @Test
    void aWorkspaceNamedThroughAJunctionRegistersTheCommandTool() throws IOException {
        assumeTrue(isWindows(), "junctions exist on Windows only");
        // the personal edition's layout: <data dir>\workspace is a junction to <data dir>\profile
        Files.createDirectories(workspace.resolve("profile/projects/session-1"));
        createJunction(workspace.resolve("workspace"), workspace.resolve("profile"));
        Path throughLink = workspace.resolve("workspace").resolve("projects").resolve("session-1");
        assertTrue(throughLink.toRealPath().toString().contains("profile"), throughLink.toRealPath().toString());

        // the production factory: the runtime resolves its directory itself and reports it without the junction
        HarnessOptions options = HarnessOptions.builder()
                .commandRuntimeFactory(directory -> new ManagedCommandRuntime(directory, Map.of())).build();

        try (DeepAgent agent = HarnessAgentFactory.build(MODEL, throughLink, options)) {
            assertTrue(agent.getTools().containsKey("bash"), "tools: " + agent.getTools().keySet());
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

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().startsWith("windows");
    }

    private static void createJunction(Path link, Path target) throws IOException {
        Process mklink = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
        String output;
        int exit;
        try {
            output = new String(mklink.getInputStream().readAllBytes());
            exit = mklink.waitFor();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
        assumeTrue(exit == 0 && Files.isDirectory(link), "mklink failed: " + output);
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
