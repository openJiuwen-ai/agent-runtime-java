/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.ingress.E2AExecutors;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.SilentAgentRun;
import com.openjiuwen.service.server.bootstrap.AgentServerApplication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Turns a document into a skill with the assembled application: the agent, its tools and its confinement are real, only
 * the model is a script. The enterprise edition serves both a tenant and a request without an identity.
 *
 * @since 2026-12-28
 */
@SpringBootTest(classes = AgentServerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "openjiuwen.agent-server.edition=enterprise")
@Import(EnterpriseConversationAssemblyTest.WithoutGateway.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Timeout(120)
class KnowledgeSkillAssemblyTest {
    @TempDir
    static Path data;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final E2ARequestContext.TenantIdentity TENANT = new E2ARequestContext.TenantIdentity("group", "bot",
            "user");
    private static final List<JsonNode> MODEL_REQUESTS = new CopyOnWriteArrayList<>();

    /** Stands for the workspace of the run in the arguments of a call. */
    private static final String WORKSPACE = "@workspace@";

    /** Tool calls the model makes, as name and arguments; then it answers with text. */
    private static final Queue<Map.Entry<String, Map<String, Object>>> SCRIPT = new ConcurrentLinkedQueue<>();

    private static HttpServer model;

    /** Set by a test that wants the model to hang; counted down when it was asked. */
    private static volatile CountDownLatch asked;
    private static volatile boolean isBroken;
    private static final CountDownLatch RELEASE = new CountDownLatch(1);

    @Autowired
    private ConfigurableApplicationContext context;

    @Autowired
    private AgentServerHandler handler;

    @Autowired
    private SilentAgentRun agent;

    @DynamicPropertySource
    static void startModelServer(DynamicPropertyRegistry registry) throws IOException {
        model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/", exchange -> {
            try (exchange) {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                MODEL_REQUESTS.add(request);
                if (asked != null) {
                    asked.countDown();
                    RELEASE.await();
                    return;
                }
                if (isBroken) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                boolean isStream = request.path("stream").asBoolean();
                String answer = JSON.writeValueAsString(answer(request, isStream));
                byte[] body = (isStream ? "data: " + answer + "\n\ndata: [DONE]\n\n" : answer)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", isStream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException stopped) {
                throw new IllegalStateException("The model server was interrupted", stopped);
            }
        });
        model.start();
        Files.writeString(Files.createDirectories(data.resolve("config")).resolve("config.yaml"), """
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: http://127.0.0.1:%d/v1
                        api_key: key-a
                """.formatted(model.getAddress().getPort()));
        registry.add("openjiuwen.agent-server.paths.data-directory", data::toString);
    }

    private static Map<String, Object> answer(JsonNode request, boolean isStream) throws IOException {
        Map.Entry<String, Map<String, Object>> call = SCRIPT.poll();
        String workspaceJson = JSON.writeValueAsString(workspaceIn(request));
        String arguments = call == null ? "" : JSON.writeValueAsString(call.getValue())
                .replace(WORKSPACE, workspaceJson.substring(1, workspaceJson.length() - 1));
        Map<String, Object> message = call == null ? Map.of("role", "assistant", "content", "done")
                : Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of("index", 0, "id",
                        "call-" + MODEL_REQUESTS.size(), "type", "function", "function", Map.of("name", call.getKey(),
                                "arguments", arguments))));
        return Map.of("id", "1", "object", isStream ? "chat.completion.chunk" : "chat.completion", "created", 1,
                "model", "model-a", "choices", List.of(Map.of("index", 0, isStream ? "delta" : "message", message,
                        "finish_reason", call == null ? "stop" : "tool_calls")));
    }

    /**
     * Reads the workspace from the system prompt, as a model that insists on absolute paths would.
     *
     * @param request the request the model received
     * @return the absolute path of the workspace the prompt names
     */
    private static String workspaceIn(JsonNode request) {
        String prompt = request.path("messages").get(0).path("content").asText();
        int start = prompt.indexOf('`', prompt.indexOf("\u5f53\u524d\u9879\u76ee\u76ee\u5f55")) + 1;
        return prompt.substring(start, prompt.indexOf('`', start));
    }

    @AfterAll
    static void stopModelServer() {
        RELEASE.countDown();
        model.stop(0);
    }

    @BeforeEach
    void forget() {
        MODEL_REQUESTS.clear();
        SCRIPT.clear();
        asked = null;
        isBroken = false;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void create_fromADocument_agentReadsItAndWritesTheSkill(boolean isTenant) throws IOException {
        E2ARequestContext.TenantIdentity tenant = isTenant ? TENANT : null;
        Path document = upload("cache.md", "Evict the oldest entry");
        SCRIPT.add(Map.entry("skill_tool", Map.of("skill_name", "workswarm-builtin")));
        SCRIPT.add(Map.entry("read_file", Map.of("path", "2/source/cache.md")));
        SCRIPT.add(Map.entry("read_file", Map.of("path", WORKSPACE + "/2/source/cache.md")));
        SCRIPT.add(Map.entry("write_file", Map.of("path", "1/output/cache-skill/SKILL.md", "content",
                "---\nname: cache-skill\ndescription: Explains caches\n---\n\n# Evict\n")));
        SCRIPT.add(Map.entry("list_files", Map.of("path", "1/output")));

        HandlerResult result = handler.skills(request(tenant, "skills.create_from_knowledge",
                Map.of("file_path", document.toString(), "skill_name", "cache-skill")));

        assertThat(result.getMessage()).isNull();
        assertThat(result.getResult()).containsEntry("success", true);
        assertThat(toolResult(1)).contains("When the system installs the result");
        assertThat(toolResult(2)).contains("Evict the oldest entry");
        assertThat(toolResult(3)).contains("absolute paths are not allowed");
        assertThat(toolResult(5)).contains("1/output/cache-skill");
        String prompt = MODEL_REQUESTS.get(0).path("messages").toString()
                .replace("\\\\", "/").replace("\\", "/");
        assertThat(prompt).contains("1/output", "2/source/cache.md")
                .doesNotContain("jiuwenswarm_skill_from_knowledge_");

        assertThat(names(handler.skills(request(tenant, "skills.list")))).contains("cache-skill");
        assertThat(names(handler.skills(request(isTenant ? null : TENANT, "skills.list"))))
                .doesNotContain("cache-skill");
        assertThat(handler.skills(request(tenant, "skills.uninstall", Map.of("name", "cache-skill"))).getResult())
                .containsEntry("success", true);
        assertThat(handler.listSessions(request(tenant, "session.list")).getResult()).containsEntry("total", 0);
        assertThat(document).doesNotExist();
        assertNoTemporaryDirectories();
    }

    @ParameterizedTest
    @ValueSource(strings = {"bash", "read_file"})
    void create_toolCallNeedsAnApproval_failsInsteadOfWaiting(String tool) throws IOException {
        SCRIPT.add(Map.entry(tool, "bash".equals(tool) ? Map.of("command", "touch x")
                : Map.of("path", data.resolve("config/config.yaml").toString())));

        HandlerResult result = handler.skills(request(null, "skills.create_from_knowledge",
                Map.of("file_path", upload("a.md", "text").toString())));

        assertThat(result.getCode()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(result.getMessage()).contains("approval", tool);
        assertThat(MODEL_REQUESTS).hasSize(1);
        assertNoTemporaryDirectories();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void run_inTheBackgroundOnATemporaryDirectory_changesTheOriginal(boolean isTenant) throws Exception {
        Path directory = Files.createTempDirectory("silent-shared-");
        Path link;
        try {
            link = Files.createSymbolicLink(data.resolve("link-" + isTenant), directory);
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available: " + unsupported.getMessage());
            return;
        }
        Files.writeString(directory.resolve("notes.md"), "Original text");
        String local = "1/" + link.getFileName() + "/notes.md";
        SCRIPT.add(Map.entry("read_file", Map.of("path", local)));
        SCRIPT.add(Map.entry("edit_file", Map.of("path", local, "old_string", "Original", "new_string", "Changed")));
        ExecutorService background = E2AExecutors.fixedPool("rebuild-", 1, 1);
        try {
            Future<SilentAgentRun.Outcome> run = background.submit(() -> agent.run(request(isTenant ? TENANT : null,
                    "skills.rebuild"), new SilentAgentRun.Task("Rewrite " + link, List.of(), List.of(link))));

            assertThat(run.get(60, TimeUnit.SECONDS).error()).isEmpty();
        } finally {
            background.shutdownNow();
        }
        assertThat(toolResult(1)).contains("Original text");
        assertThat(directory.resolve("notes.md")).hasContent("Changed text");
        Files.delete(directory.resolve("notes.md"));
        Files.delete(directory);
    }

    @Test
    void run_modelRefusesTheKey_errorNamesNeitherAddressNorKey() {
        isBroken = true;

        String error = agent.run(request(null, "skills.rebuild"), new SilentAgentRun.Task("x", List.of(), List.of()))
                .error();

        assertThat(error).isEqualTo("The agent run failed");
    }

    @Test
    void context_beginsToCloseDuringARun_endsItAndLeavesNothing() throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        asked = reached;
        Path document = upload("b.md", "text");
        ExecutorService background = E2AExecutors.fixedPool("knowledge-run-", 1, 1);
        try {
            Future<HandlerResult> run = background.submit(() -> handler.skills(request(null,
                    "skills.create_from_knowledge", Map.of("file_path", document.toString()))));
            assertThat(reached.await(60, TimeUnit.SECONDS)).isTrue();

            // The event alone runs the shutdown of the SDK, too; a closed context would fail the test listeners of
            // Spring.
            context.publishEvent(new ContextClosedEvent(context));

            assertThat(run.get(60, TimeUnit.SECONDS).getMessage()).contains("shutting down");
        } finally {
            background.shutdownNow();
        }
        assertNoTemporaryDirectories();
    }

    private static Path upload(String name, String text) throws IOException {
        return Files.writeString(Files.createTempDirectory("jiuwenswarm_skill_upload_").resolve(name), text);
    }

    private static void assertNoTemporaryDirectories() throws IOException {
        try (Stream<Path> entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            assertThat(entries.map(entry -> entry.getFileName().toString())).noneMatch(name ->
                    name.startsWith("jiuwenswarm_silent_run_") || name.startsWith("jiuwenswarm_skill_from_knowledge_"));
        }
    }

    /**
     * Finds the newest tool result the model was shown.
     *
     * @param request number of the model request, from 0
     * @return the result of the tool call before a model request
     */
    private static String toolResult(int request) {
        ArrayDeque<String> results = new ArrayDeque<>();
        MODEL_REQUESTS.get(request).path("messages").forEach(message -> {
            if ("tool".equals(message.path("role").asText())) {
                results.add(message.path("content").asText());
            }
        });
        return results.getLast();
    }

    private static List<Object> names(HandlerResult list) {
        return ((List<?>) list.getResult().get("skills")).stream()
                .<Object>map(skill -> ((Map<?, ?>) skill).get("name")).toList();
    }

    private static E2ARequestContext request(E2ARequestContext.TenantIdentity tenant, String method) {
        return request(tenant, method, Map.of());
    }

    private static E2ARequestContext request(E2ARequestContext.TenantIdentity tenant, String method,
            Map<String, ?> params) {
        return new E2ARequestContext(method, new LinkedHashMap<>(params), null, "req-" + System.nanoTime(),
                E2ARequestContext.ANONYMOUS_USER, "web", false,
                tenant == null ? Map.of() : Map.of("routing", Map.of("bot_id", tenant.botId())), tenant);
    }
}
