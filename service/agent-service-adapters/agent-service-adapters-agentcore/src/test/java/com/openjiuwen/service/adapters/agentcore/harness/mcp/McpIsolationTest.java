/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.StdioMcpServerMain.Behaviour;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs real agents, which all have the same card id, against a real MCP server and looks at what their model is
 * offered.
 *
 * @since 2026-12-23
 */
@Timeout(120)
class McpIsolationTest {
    private static final List<String> NOTES_TOOLS = List.of("mcp_notes_echo", "mcp_notes_env", "mcp_notes_hang",
            "mcp_notes_" + McpFunctionNames.tool("notes", "files.read"));

    @TempDir
    Path directory;

    private final McpConnections connections = new McpConnections();
    private LoopbackModel model;
    private Path journal;

    @BeforeEach
    void startModel() throws IOException {
        model = new LoopbackModel();
        journal = directory.resolve("journal");
    }

    @AfterEach
    void stop() {
        connections.close();
        model.close();
    }

    @Test
    void acquire_onlyOneAgentHoldsALease_noOtherAgentIsOfferedTheServer() throws IOException {
        McpLease lease = connections.acquire("", List.of(notes()));
        try (DeepAgent with = agent(lease); DeepAgent without = agent(McpLease.none())) {
            List<JsonNode> turn = turn(with, "mcp_notes_echo");
            assertThat(turn).hasSize(2).allSatisfy(request -> assertThat(LoopbackModel.mcpTools(request))
                    .containsExactlyElementsOf(NOTES_TOOLS));
            assertThat(turn.get(1).path("messages").toString()).contains("echo:hello");
            assertThat(Files.readString(journal)).contains("call echo hello");

            assertNoMcpTools(turn(without, "mcp_notes_echo"));
            try (DeepAgent later = agent(McpLease.none())) {
                assertNoMcpTools(turn(later, "mcp_notes_echo"));
            }
        }
        lease.close();

        try (DeepAgent afterwards = agent(McpLease.none())) {
            assertNoMcpTools(turn(afterwards, "mcp_notes_echo"));
        }
        assertThat(connections.tools("", "notes")).as("the connection outlives the turn").isNotEmpty();
        assertThat(Files.readString(journal).lines().filter("call echo hello"::equals)).hasSize(1);
    }

    @Test
    void acquire_agentWasBuiltBeforeTheServerConnected_agentIsNotOfferedTheServer() {
        try (DeepAgent earlier = agent(McpLease.none())) {
            connections.connect("", notes());

            assertNoMcpTools(turn(earlier, "mcp_notes_echo"));
        }
    }

    @Test
    void acquire_twoAgentsWithDifferentServers_eachIsOfferedItsOwn() throws IOException {
        try (LoopbackMcpServer remote = new LoopbackMcpServer();
                McpLease first = connections.acquire("", List.of(notes()));
                McpLease second = connections.acquire("", List.of(remote.spec("web")));
                DeepAgent one = agent(first); DeepAgent two = agent(second)) {
            assertThat(LoopbackModel.mcpTools(turn(one, "mcp_web_echo").get(0))).containsExactlyElementsOf(NOTES_TOOLS);
            assertThat(LoopbackModel.mcpTools(turn(two, "mcp_web_echo").get(0))).containsExactly("mcp_web_echo");
            assertThat(remote.count("tools/call")).isEqualTo(1);
        }
    }

    @Test
    void attachTo_toolNameAFunctionNameCannotHold_modelGetsAValidNameAndTheServerTheOriginal() throws IOException {
        String function = NOTES_TOOLS.get(3);
        try (McpLease lease = connections.acquire("", List.of(notes())); DeepAgent agent = agent(lease)) {
            turn(agent, function);

            assertThat(function).matches("[A-Za-z0-9_-]{1,64}");
            assertThat(Files.readString(journal)).contains("call files.read hello");
        }
    }

    @Test
    void attachTo_serverNamesAFunctionNameCannotHold_eachServerKeepsItsToolsUnderAValidName() throws IOException {
        List<String> names = List.of("\u9ad8\u5fb7\u5730\u56fe", "\u6587\u6863\u52a9\u624b", "my server", "my.server",
                "n".repeat(40), "n".repeat(41));
        try (LoopbackMcpServer remote = new LoopbackMcpServer();
                McpLease lease = connections.acquire("", names.stream().map(remote::spec).toList());
                DeepAgent agent = agent(lease)) {
            List<String> functions = LoopbackModel.mcpTools(turn(agent, "nothing").get(0));

            assertThat(functions).hasSize(names.size()).doesNotHaveDuplicates()
                    .allMatch(function -> function.matches("[A-Za-z0-9_-]{1,64}"))
                    .contains("mcp_" + "n".repeat(40) + "_echo");
            for (String function : functions) {
                turn(agent, function);
            }
            assertThat(remote.count("tools/call")).isEqualTo(names.size());
        }
    }

    @Test
    void attachTo_serverNamedLikeAToolOfTheAgent_bothCanBeUsed() throws IOException {
        McpServerSpec server = StdioMcpServerMain.spec("read_file", journal, Behaviour.NORMAL);
        try (McpLease lease = connections.acquire("", List.of(server)); DeepAgent agent = agent(lease)) {
            JsonNode request = turn(agent, "mcp_read_file_echo").get(0);

            assertThat(request.path("tools").findValuesAsText("name")).contains("read_file", "mcp_read_file_echo");
            assertThat(Files.readString(journal)).contains("call echo hello");
        }
    }

    private McpServerSpec notes() {
        return StdioMcpServerMain.spec("notes", journal, Behaviour.NORMAL);
    }

    private DeepAgent agent(McpLease lease) {
        return HarnessAgentFactory.build(model.definition(), directory.resolve("workspace"),
                HarnessOptions.builder().mcpLease(lease).build(), List.of(new NamedTool("read_file")));
    }

    private List<JsonNode> turn(DeepAgent agent, String tool) {
        model.takeRequests();
        agent.invoke(Map.of("query", "please call " + tool + " now", "conversation_id",
                UUID.randomUUID().toString()));
        List<JsonNode> requests = model.takeRequests();
        assertThat(requests).isNotEmpty();
        return requests;
    }

    private static void assertNoMcpTools(List<JsonNode> requests) {
        assertThat(requests).hasSize(1);
        assertThat(LoopbackModel.mcpTools(requests.get(0))).isEmpty();
    }

    /** A tool that exists only for its name. */
    private static final class NamedTool extends Tool {
        NamedTool(String name) {
            super(new ToolCard(name, name, "test tool"));
        }

        @Override
        public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return "";
        }
    }
}
