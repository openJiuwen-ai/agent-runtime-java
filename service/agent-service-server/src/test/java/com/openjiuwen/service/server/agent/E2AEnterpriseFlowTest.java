/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterprisePaths;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.http.E2AHttpController;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.filter.RequestContextFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * End-to-end checks of the enterprise flow over the real HTTP controller: the request enters through the e2a
 * controller, is dispatched to the AgentServerHandler and is answered by the adapter's real enterprise
 * implementation on the file system of the tenant profile.
 *
 * <p>The store, the orchestrator and the agent are in-memory stubs; the workspace and agent template calls
 * reach the adapters module untouched, which is what these tests pin down.
 */
class E2AEnterpriseFlowTest {
    private static final String PREFIX = "/api/v1";
    private static final String GROUP = "group-e2e";
    private static final String BOT = "bot-e2e";
    private static final String USER = "user-e2e";

    @TempDir
    Path home;

    private MockMvc mvc;
    private RecordingOrchestrator orchestrator;
    private CommandRuntimeRegistry commandRuntimes;
    private EnterpriseWorkspace workspace;
    private Path tenantProfile;

    @BeforeEach
    void setUp() throws IOException {
        Path configFile = home.resolve("config/config.yaml");
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, "models:\n  defaults:\n    - model_client_config:\n"
                + "        model_name: model-a\n        api_base: https://api.real-provider.test/v1\n"
                + "        api_key: sk-test\n", StandardCharsets.UTF_8);
        YamlModelConfigReader models = new YamlModelConfigReader(configFile, name -> null);
        RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> new NoopHandler());
        orchestrator = new RecordingOrchestrator();
        commandRuntimes = new CommandRuntimeRegistry();
        workspace = new EnterpriseWorkspace(home, EnterpriseEdition.resolve("enterprise", name -> null),
                GatewayAccess.NONE, name -> null);
        FileSessionStore store = new FileSessionStore(home.resolve("sessions"));
        AgentServerHandler handler = new AgentServerHandler(store, models, routing, orchestrator,
                commandRuntimes, home.resolve("workspace"), home, null, new ConfigRequestHandler(models),
                null, templateModel(), workspace);
        Executor executor = Executors.newSingleThreadExecutor();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, executor::execute);
        E2AHttpController controller = new E2AHttpController(dispatcher,
                Executors.newSingleThreadScheduledExecutor());
        mvc = standaloneSetup(controller).addFilters(new RequestContextFilter()).build();

        tenantProfile = EnterprisePaths.tenantProfileDirectory(home, TenantKey.of(GROUP, BOT, USER));
        Path uploads = tenantProfile.resolve("agent/workspace/uploads");
        Files.createDirectories(uploads);
        Files.writeString(uploads.resolve("note.txt"), "hello-tenant", StandardCharsets.UTF_8);
        Path packageDir = tenantProfile.resolve("agent/workspace/plugins/agent_templates/local/demo-agent");
        Files.createDirectories(packageDir);
        Files.writeString(packageDir.resolve("manifest.json"), """
                {"package_type":"agent_template","display_name":"Demo","description":"demo template",\
                "version":"1.0.0"}""", StandardCharsets.UTF_8);
    }

    @AfterEach
    void tearDown() {
        commandRuntimes.close();
        workspace.close();
    }

    @Test
    void theTenantWorkspaceFlowGoesThroughTheWholeChain() throws Exception {
        mvc.perform(tenant(get(PREFIX + "/workspace/tree")).param("relative_path", "agent/workspace/uploads"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.relative_path").value("agent/workspace/uploads"))
                .andExpect(jsonPath("$.data.entries[0].name").value("note.txt"))
                .andExpect(jsonPath("$.data.entries[0].is_dir").value(false))
                .andExpect(jsonPath("$.data.entries[0].size_bytes").value(12))
                .andExpect(jsonPath("$.data.entries[0].zone").value("artifact"))
                .andExpect(jsonPath("$.data.entries[0].deletable").value(true))
                .andExpect(jsonPath("$.data.entries[0].mime_hint").value("text/plain"));

        mvc.perform(tenant(get(PREFIX + "/workspace/preview"))
                        .param("relative_path", "agent/workspace/uploads/note.txt"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.content").value("hello-tenant"))
                .andExpect(jsonPath("$.data.truncated").value(false));

        mvc.perform(tenant(get(PREFIX + "/workspace/download"))
                        .param("relative_path", "agent/workspace/uploads/note.txt"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.filename").value("note.txt"))
                .andExpect(jsonPath("$.data.content_type").value("text/plain"))
                .andExpect(jsonPath("$.data.size_bytes").value(12))
                .andExpect(jsonPath("$.data.content_b64").value(
                        Base64.getEncoder().encodeToString("hello-tenant".getBytes(StandardCharsets.UTF_8))));

        long expectedSize = filesSize(tenantProfile);
        mvc.perform(tenant(get(PREFIX + "/workspace/usage")).param("force_refresh", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.used_bytes").value((int) expectedSize));

        mvc.perform(tenant(delete(PREFIX + "/workspace/entries")).contentType("application/json")
                        .content("{\"relative_paths\":[\"agent/workspace/uploads/note.txt\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.results[0].ok").value(true))
                .andExpect(jsonPath("$.data.results[0].freed_bytes").value(12))
                .andExpect(jsonPath("$.data.used_bytes").value((int) (expectedSize - 12)));
        assertThat(tenantProfile.resolve("agent/workspace/uploads/note.txt")).doesNotExist();
    }

    @Test
    void aBusinessFailureAnswersHttp200WithOkFalse() throws Exception {
        mvc.perform(tenant(get(PREFIX + "/workspace/preview"))
                        .param("relative_path", "agent/workspace/uploads/missing.txt"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void anotherTenantDoesNotSeeTheFilesOfTheFirst() throws Exception {
        mvc.perform(get(PREFIX + "/workspace/preview")
                        .param("relative_path", "agent/workspace/uploads/note.txt")
                        .header("X-Request-Id", "req-other").header("X-User-Id", USER)
                        .header("X-Group-Id", GROUP).header("X-Bot-Id", "bot-other"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void theAgentTemplateFlowReadsTheLocalPackageOfTheTenant() throws Exception {
        mvc.perform(tenant(get(PREFIX + "/agent-templates")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.templates[0].id").value("demo-agent"))
                .andExpect(jsonPath("$.data.templates[0].displayName").value("Demo"))
                .andExpect(jsonPath("$.data.templates[0].source").value("local"))
                .andExpect(jsonPath("$.data.templates[0].editable").value(true));

        mvc.perform(tenant(get(PREFIX + "/agent-templates/demo-agent")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.template.details").value("demo template"))
                .andExpect(jsonPath("$.data.template.version").value("1.0.0"));

        mvc.perform(tenant(get(PREFIX + "/agent-templates/demo-agent/files")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.tree[*].path", org.hamcrest.Matchers.hasItem("manifest.json")));

        mvc.perform(tenant(get(PREFIX + "/agent-templates/demo-agent/files/content"))
                        .param("path", "manifest.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.path").value("manifest.json"))
                .andExpect(jsonPath("$.data.content",
                        org.hamcrest.Matchers.containsString("\"package_type\":\"agent_template\"")));
    }

    @Test
    void anUnknownAgentTemplateIsABusinessFailure() throws Exception {
        mvc.perform(tenant(get(PREFIX + "/agent-templates/missing-agent")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"));
    }

    @Test
    void anEnterpriseChatTurnRunsTheWholeChain() throws Exception {
        String sessionId = createTenantSession();
        orchestrator.requests.clear();

        mvc.perform(tenant(post(PREFIX + "/chat/completions")).header("X-Agent-Identity-Id", "agent-e2e")
                        .contentType("application/json")
                        .content("{\"session_id\":\"" + sessionId + "\",\"query\":\"hello\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        String tenantKey = TenantKey.of(GROUP, BOT, USER);
        assertThat(orchestrator.requests).hasSize(1);
        Map<String, Object> metadata = orchestrator.requests.get(0).getMetadata();
        // The turn ran on the template model: its timeout rides along, which config.yaml models never add.
        assertThat(metadata).containsEntry(AgentServerHandler.TENANT_KEY_KEY, tenantKey)
                .containsEntry(AgentServerHandler.MODEL_TIMEOUT_SECONDS_KEY, 900L);
        assertThat(String.valueOf(metadata.get("workspace_dir"))).startsWith(tenantProfile.toString());
        @SuppressWarnings("unchecked")
        Map<String, Object> agentIdentity = (Map<String, Object>) metadata.get("agent_identity");
        assertThat(agentIdentity).containsEntry("agent_id", "agent-e2e");
        // The turn opened the tenant scope: the workspace was seeded and the Agent identity noted.
        Path tenantWorkspace = EnterprisePaths.tenantWorkspaceRoot(home, tenantKey);
        assertThat(tenantWorkspace.resolve("AGENT.md")).exists();
        assertThat(tenantWorkspace.resolve("memory/MEMORY.md")).exists();
        assertThat(tenantWorkspace.resolve(".agent_identity.json")).exists();
    }

    @Test
    void sessionsOfOneTenantAreInvisibleToAnother() throws Exception {
        String sessionId = createTenantSession();

        mvc.perform(get(PREFIX + "/sessions").header("X-Request-Id", "req-b").header("X-User-Id", USER)
                        .header("X-Group-Id", GROUP).header("X-Bot-Id", "bot-other"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.total").value(0));

        mvc.perform(get(PREFIX + "/sessions/" + sessionId).header("X-Request-Id", "req-b")
                        .header("X-User-Id", USER).header("X-Group-Id", GROUP)
                        .header("X-Bot-Id", "bot-other"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error.code").value("SESSION_NOT_FOUND"));
    }

    private String createTenantSession() throws Exception {
        String body = mvc.perform(tenant(post(PREFIX + "/sessions")).contentType("application/json")
                        .content("{\"create_token\":\"t1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andReturn().getResponse().getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).path("data")
                .path("session_id").asText();
    }

    private static long filesSize(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (IOException error) {
                    return 0L;
                }
            }).sum();
        }
    }

    private static MockHttpServletRequestBuilder tenant(MockHttpServletRequestBuilder builder) {
        return builder.header("X-Request-Id", "req-e2e").header("X-User-Id", USER).header("X-Group-Id", GROUP)
                .header("X-Bot-Id", BOT).header("X-Channel-Id", "web");
    }

    /** Does nothing; the endpoints of this test never start a turn. */
    private static final class NoopHandler implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }
    }

    /** Records the request the handler handed to the orchestrator and completes the turn. */
    private static final class RecordingOrchestrator implements ServeOrchestrator {
        final List<ServeRequest> requests = new ArrayList<>();

        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            requests.add(request);
            observer.onComplete();
        }

        @Override
        public void cancelActive(String conversationId) {
        }

        @Override
        public void resetConversation(String conversationId) {
        }
    }

    /**
     * Answers one enterprise model template with a timeout of 900 seconds.
     *
     * @return the options that answer one enterprise model template
     */
    private static EnterpriseAgentOptions templateModel() {
        return new EnterpriseAgentOptions() {
            @Override
            public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
                return Optional.of(new EnterpriseModel(new LlmModelCatalog.ModelDefinition("openai",
                        "template-key", "https://template.example.com/v1", "template-model", true),
                        Duration.ofSeconds(900)));
            }

            @Override
            public List<Map<String, Object>> mcpServers(String botId) {
                return List.of();
            }

            @Override
            public Optional<Map<String, Object>> permissionPolicy(String botId) {
                return Optional.empty();
            }

            @Override
            public boolean hasConfig(String botId) {
                return true;
            }
        };
    }
}
