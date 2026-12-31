/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptContext;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptContextRegistry;
import com.openjiuwen.service.adapters.agentcore.harness.rails.ExtensionConfig;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Runs complete turns of a production agent against a model endpoint on the loopback interface and checks what the
 * model receives.
 *
 * <p>The rails only edit a prompt builder, so a unit test of a rail cannot tell whether its section reaches the model.
 * These tests read the requests on the wire instead.
 */
@Timeout(90)
class HarnessTurnPromptTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String DATE_HEADING = "# 当前日期与时间";

    private static final String RESPONSE_HEADING = "# 输出规则";

    private static final String IDENTITY_HEADING = "# 身份";

    @TempDir
    Path root;

    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();

    private final Deque<Supplier<Map<String, Object>>> replies = new ArrayDeque<>();

    private final String conversation = "prompt-" + UUID.randomUUID();

    private HttpServer model;

    private PooledCoreRunnerLifecycle lifecycle;

    private Path project;

    private Path skills;

    @BeforeEach
    void startModel() throws IOException {
        project = Files.createDirectories(root.resolve("project"));
        skills = Files.createDirectories(root.resolve("skills"));
        lifecycle = new PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar.noop());
        model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", this::answer);
        model.start();
        RuntimePromptContextRegistry.put(new RuntimePromptContext(conversation, "test-model", List.of(), null, null,
                null, null, project, project, root, skills));
    }

    @AfterEach
    void stopModel() {
        RuntimePromptContextRegistry.remove(conversation);
        lifecycle.close();
        model.stop(0);
    }

    @Test
    void modelCall_everyCallOfATurn_carriesTheWholeSystemPromptOnce() {
        writeSkill(skills, "alpha-notes", "Alpha description", "ALPHA BODY");
        writeSkill(skills, "beta-notes", "Beta description", "BETA BODY");
        replies.add(() -> skillCall("alpha-notes"));

        runTurn(options(skills).build());

        assertThat(requests).hasSize(2);
        for (int call = 0; call < requests.size(); call++) {
            assertThat(systemPrompt(call)).as("system prompt of model call %d", call + 1)
                    .containsOnlyOnce(IDENTITY_HEADING)
                    .containsOnlyOnce("alpha-notes: Alpha description")
                    .containsOnlyOnce("beta-notes: Beta description")
                    .containsOnlyOnce(DATE_HEADING)
                    .containsPattern("当前日期：\\d{4}-\\d{2}-\\d{2}")
                    .containsOnlyOnce("当前项目目录（当前工作空间）：`" + project + "`")
                    .containsOnlyOnce(RESPONSE_HEADING);
            assertThat(systemMessageCount(call)).isEqualTo(1);
        }
        assertThat(roles(0)).containsExactly("system", "user");
        assertThat(roles(1)).containsExactly("system", "user", "assistant", "tool");
        assertThat(toolResult(1, "alpha-notes")).contains("ALPHA BODY");
    }

    @Test
    void modelCall_sectionOfALateRail_reachesTheFirstCall() {
        DeepAgentRail late = new DeepAgentRail() {
            @Override
            public int priority() {
                return -1000;
            }

            @Override
            public void beforeModelCall(AgentCallbackContext context) {
                ((ReActAgent) context.getAgent()).getSystemPromptBuilder().addSection(
                        new PromptSection("late", Map.of("cn", "LATE SECTION", "en", "LATE SECTION"), 90));
            }
        };

        runTurn(options(skills).addRail(late).build());

        assertThat(requests).hasSize(1);
        assertThat(systemPrompt(0)).containsOnlyOnce("LATE SECTION").containsOnlyOnce(RESPONSE_HEADING);
    }

    @Test
    void turn_extensionTemplates_areSeenByTheRails() {
        writeSkill(skills, "alpha-notes", "Alpha description", "ALPHA BODY");
        replies.add(() -> skillCall("alpha-notes"));
        List<Object> seen = new CopyOnWriteArrayList<>();
        DeepAgentRail reader = new DeepAgentRail() {
            @Override
            public void beforeInvoke(CallbackContext ctx) {
                seen.add(ExtensionConfig.of(ctx.getValues()));
            }

            @Override
            public void beforeToolCall(CallbackContext ctx) {
                seen.add(ExtensionConfig.of(ctx.getValues()));
            }
        };

        runTurn(options(skills).addRail(reader).extensionConfig(() -> List.of(Map.of("template_name", "one"),
                Map.of("template_name", "two", "enabled", false))).build());

        assertThat(seen).hasSize(2).containsOnly(List.of(Map.of("template_name", "one")));
        assertThat(requests.toString()).doesNotContain("extension_config");
    }

    @Test
    void modelCall_progressiveToolsSwitchedOn_stillOffersTheTools() {
        runTurn(options(skills).progressiveToolEnabled(true).build());

        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).path("tools").findValuesAsText("name")).contains("read_file", "todo_create");
    }

    @Test
    void modelCall_disabledSkill_isNeitherListedNorReadable() {
        writeSkill(skills, "alpha-notes", "Alpha description", "ALPHA BODY");
        writeSkill(skills, "beta-notes", "Beta description", "BETA BODY");
        replies.add(() -> skillCall("alpha-notes", "beta-notes"));

        runTurn(options(skills).disableSkills(List.of("beta-notes")).build());

        assertThat(requests).hasSize(2);
        for (int call = 0; call < requests.size(); call++) {
            assertThat(systemPrompt(call)).contains("alpha-notes: Alpha description").doesNotContain("beta-notes");
        }
        // The model asks for the disabled skill by name in this script, so only its body must stay away.
        assertThat(requests.get(0).toString()).doesNotContain("beta-notes");
        assertThat(requests.get(1).toString()).doesNotContain("BETA BODY").doesNotContain("Beta description");
        assertThat(toolResult(1, "alpha-notes")).contains("ALPHA BODY");
        assertThat(toolResult(1, "beta-notes")).contains("Skill not found: beta-notes");
    }

    @Test
    void modelCall_duplicateSkillName_firstDirectoryWins() throws IOException {
        Path second = Files.createDirectories(root.resolve("more-skills"));
        writeSkill(skills, "alpha-notes", "First description", "FIRST BODY");
        writeSkill(second, "alpha-notes", "Second description", "SECOND BODY");
        writeSkill(second, "beta-notes", "Beta description", "BETA BODY");
        replies.add(() -> skillCall("alpha-notes", "beta-notes"));

        runTurn(options(skills, second).build());

        assertThat(systemPrompt(0)).containsOnlyOnce("alpha-notes: First description")
                .contains("beta-notes: Beta description").doesNotContain("Second description");
        assertThat(toolResult(1, "alpha-notes")).contains("FIRST BODY").doesNotContain("SECOND BODY");
        assertThat(toolResult(1, "beta-notes")).contains("BETA BODY");
    }

    @Test
    void modelCall_skillAddedDuringTheTurn_isListedAndReadableInTheSameTurn() {
        writeSkill(skills, "alpha-notes", "Alpha description", "ALPHA BODY");
        // The skill appears while the model works on its first answer, as if a tool had saved it.
        replies.add(() -> {
            writeSkill(skills, "gamma-notes", "Gamma description", "GAMMA BODY");
            return skillCall("alpha-notes");
        });
        replies.add(() -> skillCall("gamma-notes"));

        runTurn(options(skills).build());

        assertThat(requests).hasSize(3);
        assertThat(systemPrompt(0)).doesNotContain("gamma-notes");
        assertThat(systemPrompt(1)).containsOnlyOnce("gamma-notes: Gamma description");
        assertThat(toolResult(2, "gamma-notes")).contains("GAMMA BODY");
    }

    private HarnessOptions.Builder options(Path... directories) {
        HarnessOptions.Builder builder = HarnessOptions.builder();
        for (Path directory : directories) {
            builder.addSkillDirectory(directory.toString());
        }
        return builder;
    }

    private List<QueryChunk> runTurn(HarnessOptions options) {
        ModelDefinition definition = new ModelDefinition("openai", "test-only-not-a-credential",
                "http://127.0.0.1:" + model.getAddress().getPort() + "/v1", "test-model", true);
        AgentHandler handler = HarnessAgentFactory.buildHandler(definition, project, options, lifecycle);
        Observer observer = new Observer();
        try {
            handler.start();
            ServeRequest request = new ServeRequest();
            request.setConversationId(conversation);
            request.setUserId("test-user");
            request.setMessages(List.of(Map.of("role", "user", "content", "Use the notes.")));
            handler.streamQuery(request, observer);
        } finally {
            handler.stop();
        }
        assertThat(observer.errors).isEmpty();
        assertThat(observer.isComplete).isTrue();
        return observer.chunks;
    }

    private String systemPrompt(int call) {
        StringBuilder text = new StringBuilder();
        for (JsonNode message : requests.get(call).path("messages")) {
            if ("system".equals(message.path("role").asText())) {
                text.append(message.path("content").asText()).append("\n\n");
            }
        }
        return text.toString();
    }

    private long systemMessageCount(int call) {
        return roles(call).stream().filter("system"::equals).count();
    }

    private List<String> roles(int call) {
        List<String> roles = new ArrayList<>();
        requests.get(call).path("messages").forEach(message -> roles.add(message.path("role").asText()));
        return roles;
    }

    private String toolResult(int call, String skill) {
        for (JsonNode message : requests.get(call).path("messages")) {
            if (("call-" + skill).equals(message.path("tool_call_id").asText())) {
                return message.path("content").asText();
            }
        }
        throw new AssertionError("no tool result for " + skill + " in model call " + (call + 1));
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            Supplier<Map<String, Object>> scripted;
            synchronized (replies) {
                requests.add(body);
                scripted = replies.poll();
            }
            Map<String, Object> message = scripted == null
                    ? Map.of("role", "assistant", "content", "TURN DONE") : scripted.get();
            String finish = message.containsKey("tool_calls") ? "tool_calls" : "stop";
            String response;
            if (body.path("stream").asBoolean()) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                response = "data: " + envelope("chat.completion.chunk", Map.of("index", 0, "delta", message))
                        + "\n\ndata: " + envelope("chat.completion.chunk",
                                Map.of("index", 0, "delta", Map.of(), "finish_reason", finish))
                        + "\n\ndata: [DONE]\n\n";
            } else {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                response = envelope("chat.completion", Map.of("index", 0, "message", message,
                        "finish_reason", finish));
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String envelope(String type, Map<String, Object> choice) throws IOException {
        return JSON.writeValueAsString(Map.of("id", "model-test", "object", type, "created", 1, "model", "test-model",
                "choices", List.of(choice)));
    }

    private static Map<String, Object> skillCall(String... names) {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (String name : names) {
            calls.add(Map.of("index", calls.size(), "id", "call-" + name, "type", "function", "function",
                    Map.of("name", "skill_tool", "arguments", "{\"skill_name\":\"" + name + "\"}")));
        }
        return Map.of("role", "assistant", "content", "", "tool_calls", calls);
    }

    private static void writeSkill(Path directory, String name, String description, String body) {
        try {
            Path skill = Files.createDirectories(directory.resolve(name));
            Files.writeString(skill.resolve("SKILL.md"),
                    "---\nname: " + name + "\ndescription: " + description + "\n---\n" + body + "\n");
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** Collects the outcome of one streamed turn. */
    private static final class Observer implements QueryStreamObserver {
        private final List<QueryChunk> chunks = new CopyOnWriteArrayList<>();

        private final List<Throwable> errors = new CopyOnWriteArrayList<>();

        private volatile boolean isComplete;

        @Override
        public void onNext(QueryChunk chunk) {
            chunks.add(chunk);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }

        @Override
        public void onComplete() {
            isComplete = true;
        }
    }
}
