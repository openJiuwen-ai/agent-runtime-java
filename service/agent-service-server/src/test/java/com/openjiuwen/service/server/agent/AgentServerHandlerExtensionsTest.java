/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptContextRegistry;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.DefaultServeOrchestrator;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SkillStores;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.mcp.McpRequestHandler;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionMetadata.SessionEquipment;
import com.openjiuwen.service.server.skill.SkillRequestHandler;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Covers the skills and MCP servers of a chat turn from the request to the agent: which selection a turn uses, when
 * the session records it, what the model and the history see, and what a server that is down does to the session.
 *
 * <p>The turns run through the orchestrator and the routing handler; only the lookup of a server and the agent are
 * fakes.
 *
 * @since 2026-12-23
 */
class AgentServerHandlerExtensionsTest {
    private static final AtomicInteger REQUESTS = new AtomicInteger();

    @TempDir
    Path home;

    /** Equipment of every built agent, oldest first. */
    private final List<TurnEquipment> equipped = new ArrayList<>();
    private final List<ServeRequest> served = new ArrayList<>();

    /** The recorded selection at the moment the agent runs. */
    private final List<SessionEquipment> recordedDuringTurn = new ArrayList<>();
    private Set<String> down = Set.of();
    private RuntimeException resolveFailure;
    private boolean isAskForApproval;
    private FileSessionStore store;
    private CommandRuntimeRegistry runtimes;
    private AgentServerHandler handler;

    @BeforeEach
    void setUp() throws IOException {
        Path config = Files.createDirectories(home.resolve("config")).resolve("config.yaml");
        Files.writeString(config, """
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                        api_key: key-a
                """, StandardCharsets.UTF_8);
        store = new FileSessionStore(home.resolve("sessions"));
        runtimes = new CommandRuntimeRegistry();
        ExtensionPathResolver paths = new ExtensionPathResolver(home);
        SkillStores stores = new SkillStores(paths, home.resolve("builtin"), home.resolve("skills"));
        FileDownloadTokens tokens = new FileDownloadTokens(home.resolve("config"), name -> null);
        AgentServerExtensions extensions = new AgentServerExtensions(paths,
                new SkillRequestHandler(stores::of, tokens),
                new McpRequestHandler(paths, name -> null, new McpConnections()), (request, names) -> {
            if (resolveFailure != null) {
                throw resolveFailure;
            }
            return new TurnEquipment(stores.of(request).searchDirectories(), Set.of(),
                    paths.resolve(request).scope(),
                    names.stream().map(AgentServerHandlerExtensionsTest::spec).toList());
        }, tokens);
        YamlModelConfigReader models = new YamlModelConfigReader(config, name -> null);
        RoutingAgentHandler routing = new RoutingAgentHandler((profile, equipment, request) -> {
            List<String> unavailable = equipment.mcpServers().stream().map(McpServerSpec::name)
                    .filter(down::contains).toList();
            if (!unavailable.isEmpty()) {
                throw new McpUnavailableException(unavailable);
            }
            equipped.add(equipment);
            return new FakeAgent();
        });
        handler = new AgentServerHandler(store, models, routing,
                new DefaultServeOrchestrator(routing, new ActiveStreamRegistry()), runtimes, home.resolve("workspace"),
                home, null, null, null, EnterpriseAgentOptions.EMPTY, null, null, extensions);
    }

    @AfterEach
    void tearDown() {
        runtimes.close();
    }

    @Test
    void chat_mcpListThenAbsentThenEmpty_replacesKeepsAndClears() {
        String session = createSession();

        chat(session, "query", "one", "mcp", List.of("amap", "files"));
        chat(session, "query", "two");
        assertThat(recorded(session).mcp()).containsExactly("amap", "files");
        chat(session, "query", "three", "mcp", List.of("files"));
        chat(session, "query", "four", "mcp", List.of());
        chat(session, "query", "five");

        assertThat(equipped).extracting(AgentServerHandlerExtensionsTest::serverNames).containsExactly(
                List.of("amap", "files"), List.of("amap", "files"), List.of("files"), List.of(), List.of());
        assertThat(recorded(session)).isEqualTo(SessionEquipment.EMPTY);
    }

    @Test
    void chat_selection_isRecordedBeforeTheAgentRuns() {
        String session = createSession();

        chat(session, "query", "one", "mcp", List.of("amap"));

        // A page that is reloaded during a long turn already shows the switch.
        assertThat(recordedDuringTurn).extracting(SessionEquipment::mcp).containsExactly(List.of("amap"));
    }

    @Test
    void chat_withoutAnySelection_recordsNothing() {
        String session = createSession();

        chat(session, "query", "one");

        assertThat(store.get(session).orElseThrow().sessionEquipment()).isNull();
        assertThat(handler.getSession(request("session.get_metadata", "session_id", session)).getResult())
                .doesNotContainKey("session_equipment");
    }

    @Test
    void getSessionAndCreateSession_returnTheEquipment() {
        String session = createSession();
        chat(session, "query", "one", "mcp", List.of("amap"), "plugin_names", List.of("p"), "preset_mcp_applied",
                List.of("x"), "agent_template_name", "expert");

        Map<String, Object> expected = Map.of("agent_template_name", "expert", "plugin_names", List.of("p"), "mcp",
                List.of("amap"), "preset_mcp_applied", List.of("x"));
        assertThat(handler.getSession(request("session.get_metadata", "session_id", session)).getResult())
                .containsEntry("session_equipment", expected);
        // The same create token answers the existing session.
        assertThat(handler.createSession(request("session.create", "create_token", "token")).getResult())
                .containsEntry("session_equipment", expected);
    }

    @Test
    void chat_unavailableServer_failsTheTurnAndKeepsTheRecordedSelection() {
        String session = createSession();
        chat(session, "query", "one", "mcp", List.of("files"));
        down = Set.of("amap");

        RecordingChannel failed = chat(session, "query", "two", "mcp", List.of("amap"));

        assertThat(failed.events()).filteredOn(event -> "chat.error".equals(event.get("event_type")))
                .singleElement().satisfies(event -> assertThat(event.toString())
                .contains("Requested MCP capability unavailable: amap"));
        assertThat(failed.isClosed).isTrue();
        assertThat(served).hasSize(1);
        SessionMetadata after = store.get(session).orElseThrow();
        assertThat(after.isProcessing()).isFalse();
        assertThat(after.sessionEquipment().mcp()).containsExactly("files");
        // The session is usable at once.
        chat(session, "query", "three");
        assertThat(serverNames(equipped.get(1))).containsExactly("files");
    }

    @Test
    void chat_equipmentCannotBeRead_failsWithoutTouchingTheSession() {
        String session = createSession();
        resolveFailure = new IllegalStateException("state is damaged");

        RecordingChannel failed = chat(session, "query", "one");

        assertThat(failed.frames).singleElement().satisfies(frame -> assertThat(frame.body().toString())
                .contains("state is damaged"));
        assertThat(failed.isClosed).isTrue();
        assertThat(store.get(session).orElseThrow().isProcessing()).isFalse();
        assertThat(store.recentHistory(session, 10)).isEmpty();
    }

    @Test
    void chat_approvalAnswer_resumesWithTheServersOfThePausedTurn() {
        String session = createSession();
        isAskForApproval = true;
        chat(session, "query", "one", "mcp", List.of("amap"));
        isAskForApproval = false;

        // The WebUI repeats its switches with the answer, and the user may have changed them meanwhile.
        chat(session, "answers", List.of(Map.of("selected_options", List.of("approve"))), "mcp", List.of("files"));

        assertThat(equipped).extracting(AgentServerHandlerExtensionsTest::serverNames).containsExactly(
                List.of("amap"), List.of("amap"));
        assertThat(served.get(1).getMetadata()).containsKey("runtime.remoteToolResults");
        // The changed switch is not lost; it applies from the next message on.
        assertThat(recorded(session).mcp()).containsExactly("files");
        chat(session, "query", "two");
        assertThat(serverNames(equipped.get(2))).containsExactly("files");
    }

    @Test
    void chat_approvalAnswerWithoutSelection_resumesWithTheServersOfThePausedTurn() {
        String session = createSession();
        isAskForApproval = true;
        chat(session, "query", "one", "mcp", List.of("amap"));

        chat(session, "answers", List.of(Map.of("selected_options", List.of("approve"))));
        chat(session, "answers", List.of(Map.of("selected_options", List.of("approve"))), "mcp", List.of());

        // The first resumed turn paused again, so the second answer belongs to it.
        assertThat(equipped).extracting(AgentServerHandlerExtensionsTest::serverNames).containsExactly(
                List.of("amap"), List.of("amap"), List.of("amap"));
    }

    @Test
    void chat_skillsAndScene_reachTheModelOnceAndTheHistoryInPlainForm() {
        String session = createSession();

        chat(session, "query", "make one", "skills", List.of("workswarm-builtin"), "metadata",
                Map.of("scene", "create_skill"));
        chat(session, "query", "go on", "skills", List.of());

        assertThat(served.get(0).getMessages()).containsExactly(Map.of("role", "user", "content",
                "<request_context><skills_to_use><skill>workswarm-builtin</skill></skills_to_use>"
                        + "<metadata name=\"scene\">create_skill</metadata></request_context>\n\nmake one"));
        assertThat(served.get(1).getMessages().toString()).doesNotContain("request_context");
        assertThat(served.get(1).getMessages().get(0)).isEqualTo(Map.of("role", "user", "content", "make one"));

        List<HistoryRecord> users = store.recentHistory(session, 10).stream()
                .filter(record -> "user".equals(record.role())).toList();
        assertThat(users).extracting(HistoryRecord::content).containsExactly("make one", "go on");
        assertThat(users.get(0).toMap()).containsEntry("skills", List.of("workswarm-builtin"));
        assertThat(users.get(1).toMap()).doesNotContainKey("skills");
        assertThat(store.get(session).orElseThrow().title()).isEqualTo("make one");
    }

    @Test
    void chat_promptNamesTheManagedSkillsDirectory() {
        String session = createSession();

        chat(session, "query", "one");

        assertThat(RuntimePromptContextRegistry.get(session).orElseThrow().skillsDirectory())
                .isEqualTo(ExtensionPaths.personal(home).skillsDirectory().toAbsolutePath().normalize());
    }

    @Test
    void chat_twoTenants_doNotShareSkillsScopeOrSelection() {
        E2ARequestContext.TenantIdentity first = new E2ARequestContext.TenantIdentity("g1", "b", "user");
        E2ARequestContext.TenantIdentity second = new E2ARequestContext.TenantIdentity("g2", "b", "user");
        for (E2ARequestContext.TenantIdentity tenant : List.of(first, second)) {
            String session = String.valueOf(handler.createSession(request(tenant, "session.create", "create_token",
                    "token")).getResult().get("session_id"));
            handler.chat(request(tenant, "chat.send", "session_id", session, "query", "hi", "mcp",
                    List.of("amap")), new RecordingChannel());
        }
        chat(createSession(), "query", "hi");

        Path firstSkills = skillsOf(first);
        Path secondSkills = skillsOf(second);
        Path personalSkills = ExtensionPaths.personal(home.toAbsolutePath().normalize()).skillsDirectory();
        assertThat(equipped.get(0).skillDirectories()).contains(firstSkills)
                .doesNotContain(secondSkills, personalSkills);
        assertThat(equipped.get(1).skillDirectories()).contains(secondSkills)
                .doesNotContain(firstSkills, personalSkills);
        assertThat(equipped.get(2).skillDirectories()).contains(personalSkills)
                .doesNotContain(firstSkills, secondSkills);
        assertThat(equipped).extracting(TurnEquipment::mcpScope).doesNotHaveDuplicates();
    }

    @Test
    void skillsAndMcp_withoutExtensions_areNotImplemented() {
        AgentServerHandler plain = new AgentServerHandler(store, null, null, null, runtimes, home, home);

        assertThat(List.of(plain.skills(request("skills.list")), plain.mcp(request("mcp.list"))))
                .extracting(HandlerResult::getCode).containsOnly(E2AConstants.CODE_METHOD_NOT_FOUND);
    }

    private String createSession() {
        return String.valueOf(handler.createSession(request("session.create", "create_token", "token")).getResult()
                .get("session_id"));
    }

    private RecordingChannel chat(String session, Object... keyValues) {
        List<Object> all = new ArrayList<>(List.of("session_id", session));
        all.addAll(List.of(keyValues));
        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", all.toArray()), channel);
        return channel;
    }

    private SessionEquipment recorded(String session) {
        return store.get(session).orElseThrow().sessionEquipment();
    }

    private Path skillsOf(E2ARequestContext.TenantIdentity tenant) {
        return ExtensionPaths.enterprise(home.toAbsolutePath().normalize(), TenantKey.of(tenant.groupId(),
                tenant.botId(), tenant.userId())).skillsDirectory();
    }

    private static List<String> serverNames(TurnEquipment equipment) {
        return equipment.mcpServers().stream().map(McpServerSpec::name).toList();
    }

    private static McpServerSpec spec(String name) {
        return new McpServerSpec(name, McpServerSpec.SSE, "", List.of(), Map.of(), "http://localhost:1", Map.of(),
                null);
    }

    private static E2ARequestContext request(String method, Object... keyValues) {
        return request(null, method, keyValues);
    }

    private static E2ARequestContext request(E2ARequestContext.TenantIdentity tenant, String method,
            Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return new E2ARequestContext(method, params, params.get("session_id") instanceof String id ? id : null,
                "req-" + REQUESTS.incrementAndGet(), E2ARequestContext.ANONYMOUS_USER, "web", true, Map.of(), tenant);
    }

    /** Answers at once, or asks the user to approve a tool call. */
    private final class FakeAgent implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            served.add(request);
            store.get(request.getConversationId()).map(SessionMetadata::sessionEquipment)
                    .ifPresent(recordedDuringTurn::add);
            if (isAskForApproval) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("source", "permission_interrupt",
                        "toolCallId", "call-1", "toolName", "mcp_amap_search")));
            }
            observer.onComplete();
        }
    }

    private static final class RecordingChannel implements ResponseChannel {
        private final List<E2AResponse> frames = new ArrayList<>();
        private boolean isClosed;

        @Override
        public void send(E2AResponse response) {
            frames.add(response);
        }

        @Override
        public void close() {
            isClosed = true;
        }

        private List<Map<?, ?>> events() {
            List<Map<?, ?>> events = new ArrayList<>();
            for (E2AResponse frame : frames) {
                Object event = frame.body().get(frame.isFinalFrame() ? E2AResponse.BODY_RESULT
                        : E2AResponse.BODY_DELTA);
                if (event instanceof Map<?, ?> map) {
                    events.add(map);
                }
            }
            return events;
        }
    }
}
