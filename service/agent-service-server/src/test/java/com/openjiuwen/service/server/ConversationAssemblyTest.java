/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.RoutingAgentHandler;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.bootstrap.AgentServerApplication;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Runs whole turns through the assembled application against a model server and an MCP server on the loopback
 * interface, and checks what the model is told about skills and which MCP tools it is given.
 *
 * @since 2026-12-23
 */
@SpringBootTest(classes = AgentServerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext
class ConversationAssemblyTest {
    static final List<JsonNode> MODEL_REQUESTS = new CopyOnWriteArrayList<>();
    static final E2ARequestContext.TenantIdentity TENANT = new E2ARequestContext.TenantIdentity("group", "bot",
            "user");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    static Path data;

    /** Name of the tool the model calls in answer to the next request, empty to answer with text. */
    private static volatile String nextToolCall = "";

    private static HttpServer model;

    @Autowired
    AgentServerHandler handler;
    @Autowired
    private ConfigurableApplicationContext context;

    @DynamicPropertySource
    static void startModelServer(DynamicPropertyRegistry registry) throws IOException {
        model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            MODEL_REQUESTS.add(request);
            boolean isStream = request.path("stream").asBoolean();
            String call = nextToolCall;
            nextToolCall = "";
            String message = call.isEmpty() ? "{\"role\":\"assistant\",\"content\":\"done\"}"
                    : "{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"index\":0,\"id\":\"call-1\","
                    + "\"type\":\"function\",\"function\":{\"name\":\"" + call
                    + "\",\"arguments\":\"{\\\"" + ("bash".equals(call) ? "command" : "text")
                    + "\\\":\\\"hi\\\"}\"}}]}";
            String answer = "{\"id\":\"1\",\"object\":\"chat.completion\",\"model\":\"model-a\",\"choices\":["
                    + "{\"index\":0,\"" + (isStream ? "delta" : "message") + "\":" + message + ",\"finish_reason\":\""
                    + (call.isEmpty() ? "stop" : "tool_calls") + "\"}]}";
            byte[] body = (isStream ? "data: " + answer + "\n\ndata: [DONE]\n\n" : answer)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", isStream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        model.start();
        Path config = Files.createDirectories(data.resolve("config")).resolve("config.yaml");
        Files.writeString(config, """
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: http://127.0.0.1:%d/v1
                        api_key: key-a
                """.formatted(model.getAddress().getPort()));
        writeSkill(ExtensionPaths.personal(data).skillsDirectory(), "personal-skill");
        writeSkill(ExtensionPaths.enterprise(data, TenantKey.of(TENANT.groupId(), TENANT.botId(), TENANT.userId()))
                .skillsDirectory(), "tenant-skill");
        writeSkill(data.resolve("skills"), "installed-skill");
        registry.add("openjiuwen.agent-server.paths.data-directory", data::toString);
    }

    @AfterAll
    static void stopModelServer() {
        model.stop(0);
    }

    @BeforeEach
    void forgetRequests() {
        MODEL_REQUESTS.clear();
        nextToolCall = "";
    }

    @Test
    void chat_skillHint_belongsToItsMessageOnly() {
        String session = createSession(null);

        chat(null, session, Map.of("query", "first question", "skills", List.of("personal-skill"), "metadata",
                Map.of("scene", "create_skill")));
        assertThat(lastUserText()).isEqualTo("<request_context><skills_to_use><skill>personal-skill</skill>"
                + "</skills_to_use><metadata name=\"scene\">create_skill</metadata></request_context>"
                + "\n\nfirst question");

        MODEL_REQUESTS.clear();
        chat(null, session, Map.of("query", "second question"));

        // agent-core keeps the conversation of a session in memory, so the first message may still carry its block.
        assertThat(lastUserText()).isEqualTo("second question");
        assertThat(messages()).contains("first question", "done");
    }

    @Test
    void chat_skillsOfATenant_areInvisibleToOthers() {
        chat(null, createSession(null), Map.of("query", "hello"));
        assertThat(messages()).contains("personal-skill", "installed-skill").doesNotContain("tenant-skill");

        MODEL_REQUESTS.clear();
        chat(TENANT, createSession(TENANT), Map.of("query", "hello"));
        assertThat(messages()).contains("tenant-skill", "installed-skill").doesNotContain("personal-skill");
    }

    @Test
    void chat_skillSwitchedOff_isHiddenFromTheNextMessageOn() {
        String session = createSession(null);
        chat(null, session, Map.of("query", "hello"));
        assertThat(systemPrompt()).contains("personal-skill", "installed-skill");

        handler.skills(request(null, "skills.toggle", "name", "personal-skill", "enabled", false));
        try {
            MODEL_REQUESTS.clear();
            chat(null, session, Map.of("query", "hello"));
            assertThat(systemPrompt()).contains("installed-skill").doesNotContain("personal-skill");
        } finally {
            handler.skills(request(null, "skills.toggle", "name", "personal-skill", "enabled", true));
        }

        MODEL_REQUESTS.clear();
        chat(null, session, Map.of("query", "hello"));
        assertThat(systemPrompt()).contains("personal-skill");
    }

    @Test
    void chat_selectedServer_isAvailableInThatSessionOnly() throws IOException {
        try (EchoMcpServer server = new EchoMcpServer()) {
            connect(null, "echo-one", server);
            String selecting = createSession(null);
            nextToolCall = "mcp_echo-one_echo";

            chat(null, selecting, Map.of("query", "call it", "mcp", List.of("echo-one")));

            // The second model call carries the result of the MCP tool.
            assertThat(tools(0)).contains("mcp_echo-one_echo");
            assertThat(MODEL_REQUESTS).hasSize(2);
            assertThat(MODEL_REQUESTS.get(1).path("messages").toString()).contains("echo:hi");

            MODEL_REQUESTS.clear();
            chat(null, createSession(null), Map.of("query", "hello"));
            chat(TENANT, createSession(TENANT), Map.of("query", "hello", "mcp", List.of("echo-one")));
            chat(null, selecting, Map.of("query", "again"));
            chat(null, selecting, Map.of("query", "without", "mcp", List.of()));

            assertThat(tools(0)).doesNotContain("mcp_echo-one_echo");
            assertThat(tools(1)).doesNotContain("mcp_echo-one_echo");
            assertThat(tools(2)).contains("mcp_echo-one_echo");
            assertThat(tools(3)).doesNotContain("mcp_echo-one_echo");
        }
    }

    @Test
    void chat_serverDown_failsThatTurnBeforeTheModelRuns() throws IOException {
        String session = createSession(null);
        try (EchoMcpServer server = new EchoMcpServer()) {
            connect(null, "echo-two", server);
        }
        // The server is gone and so is its open connection, as after a restart of this process.
        context.getBean(McpConnections.class).disconnect("", "echo-two");

        List<String> frames = send(null, session, Map.of("query", "hello", "mcp", List.of("echo-two")));

        assertThat(frames).anyMatch(frame -> frame.contains("chat.error")
                && frame.contains("Requested MCP capability unavailable: echo-two"));
        assertThat(MODEL_REQUESTS).isEmpty();
        assertThat(handler.getSession(request(null, "session.get_metadata", "session_id", session)).getResult())
                .containsEntry("is_processing", false).doesNotContainKey("session_equipment");
        chat(null, session, Map.of("query", "hello"));
        assertThat(MODEL_REQUESTS).hasSize(1);
    }

    @Test
    void chat_approvalAnswer_keepsTheServersOfThePausedTurn() throws IOException {
        try (EchoMcpServer server = new EchoMcpServer()) {
            connect(null, "echo-three", server);
            String session = createSession(null);
            nextToolCall = "bash";
            List<String> paused = send(null, session, Map.of("query", "list files", "mcp", List.of("echo-three")));
            assertThat(paused).anyMatch(frame -> frame.contains("chat.ask_user_question"));

            MODEL_REQUESTS.clear();
            chat(null, session, Map.of("answers", List.of(Map.of("selected_options", List.of("reject"))), "mcp",
                    List.of()));

            assertThat(tools(0)).contains("mcp_echo-three_echo");
        }
    }

    @Test
    void context_shutdown_closesConnectionsAfterTheTurnsAndBeforeTheRunner() {
        var beans = context.getBeanFactory();
        String connections = context.getBeanNamesForType(McpConnections.class)[0];

        // Spring destroys a bean only after every bean that depends on it.
        assertThat(beans.getDependentBeans(connections))
                .contains(context.getBeanNamesForType(RoutingAgentHandler.class));
        assertThat(beans.getDependenciesForBean(connections))
                .contains(context.getBeanNamesForType(PooledCoreRunnerLifecycle.class));
    }

    static void writeSkill(Path directory, String name) throws IOException {
        Files.writeString(Files.createDirectories(directory.resolve(name)).resolve("SKILL.md"),
                "---\nname: " + name + "\ndescription: Test skill " + name + "\n---\nBody\n");
    }

    String createSession(E2ARequestContext.TenantIdentity tenant) {
        return String.valueOf(handler.createSession(request(tenant, "session.create", "create_token",
                "token-" + System.nanoTime())).getResult().get("session_id"));
    }

    void connect(E2ARequestContext.TenantIdentity tenant, String name, EchoMcpServer server) {
        assertThat(handler.mcp(request(tenant, "mcp.register_custom", "name", name, "transport",
                "streamable-http", "url",
                server.url())).isSuccess()).isTrue();
        assertThat(handler.mcp(request(tenant, "mcp.connect", "name", name)).isSuccess()).isTrue();
    }

    void chat(E2ARequestContext.TenantIdentity tenant, String session, Map<String, ?> params) {
        assertThat(send(tenant, session, params)).noneMatch(body -> body.contains("chat.error"));
    }

    /**
     * Runs a turn on this thread and returns the bodies of its frames.
     *
     * @param tenant the tenant the request is made for
     * @param session the id of the session the turn runs in
     * @param params the request parameters besides the session id
     * @return the bodies of the frames the turn emitted
     */
    List<String> send(E2ARequestContext.TenantIdentity tenant, String session, Map<String, ?> params) {
        Map<String, Object> all = new LinkedHashMap<>(params);
        all.put("session_id", session);
        List<String> frames = new ArrayList<>();
        handler.chat(request(tenant, "chat.send", all), new ResponseChannel() {
            @Override
            public void send(E2AResponse response) {
                frames.add(response.body().toString());
            }

            @Override
            public void close() {
                // The turn runs on the calling thread, so its end needs no signal.
            }
        });
        return frames;
    }

    static E2ARequestContext request(E2ARequestContext.TenantIdentity tenant, String method,
            Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return request(tenant, method, params);
    }

    private static E2ARequestContext request(E2ARequestContext.TenantIdentity tenant, String method,
            Map<String, Object> params) {
        return new E2ARequestContext(method, params, params.get("session_id") instanceof String id ? id : null,
                "req-" + System.nanoTime(), E2ARequestContext.ANONYMOUS_USER, "web", true,
                tenant == null ? Map.of() : Map.of("routing", Map.of("bot_id", tenant.botId())), tenant);
    }

    static List<String> tools(int request) {
        List<String> names = new ArrayList<>();
        MODEL_REQUESTS.get(request).path("tools").forEach(tool -> names.add(tool.at("/function/name").asText()));
        return names;
    }

    /**
     * Returns the system message of the first model call since the requests were last cleared.
     *
     * @return the system message of the first model call since the requests were last cleared
     */
    static String systemPrompt() {
        return MODEL_REQUESTS.get(0).path("messages").get(0).path("content").asText();
    }

    private static String messages() {
        assertThat(MODEL_REQUESTS).isNotEmpty();
        return MODEL_REQUESTS.get(0).path("messages").toString();
    }

    private static String lastUserText() {
        assertThat(MODEL_REQUESTS).isNotEmpty();
        String text = "";
        for (JsonNode message : MODEL_REQUESTS.get(0).path("messages")) {
            if ("user".equals(message.path("role").asText())) {
                text = message.path("content").asText();
            }
        }
        return text;
    }

    /** An MCP server with the tool {@code echo}. */
    static final class EchoMcpServer implements AutoCloseable {
        private final HttpServer server;

        EchoMcpServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/mcp", exchange -> {
                try (exchange) {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    JsonNode request = body.length == 0 ? JSON.createObjectNode() : JSON.readTree(body);
                    if (!request.has("id")) {
                        exchange.sendResponseHeaders("POST".equals(exchange.getRequestMethod()) ? 202 : 405, -1);
                        return;
                    }
                    byte[] answer = JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result",
                            result(request)));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, answer.length);
                    exchange.getResponseBody().write(answer);
                }
            });
            server.start();
        }

        private static Map<String, Object> result(JsonNode request) {
            return switch (request.path("method").asText()) {
                case "initialize" -> Map.of("protocolVersion", request.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "echo", "version", "1"));
                case "tools/list" -> Map.of("tools", List.of(Map.of("name", "echo", "description", "Repeats the text",
                        "inputSchema", Map.of("type", "object", "properties",
                        Map.of("text", Map.of("type", "string"))))));
                case "tools/call" -> Map.of("content", List.of(Map.of("type", "text", "text",
                        "echo:" + request.at("/params/arguments/text").asText())));
                default -> Map.of();
            };
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
