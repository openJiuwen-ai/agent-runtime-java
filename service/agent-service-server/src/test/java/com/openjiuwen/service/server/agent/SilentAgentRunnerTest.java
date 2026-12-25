/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptContextRegistry;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.DefaultServeOrchestrator;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.ingress.E2AExecutors;
import com.openjiuwen.service.server.agent.SilentAgentRun.Outcome;
import com.openjiuwen.service.server.agent.SilentAgentRun.Task;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Covers the silent run through the request handler and the orchestrator; only the agent is a fake.
 *
 * @since 2026-12-28
 */
@Timeout(60)
class SilentAgentRunnerTest {
    @TempDir
    Path home;

    private final List<ServeRequest> served = new ArrayList<>();
    private final List<String> models = new ArrayList<>();
    private final List<String> released = new ArrayList<>();
    private Work work = (workspace, observer) -> observer.onComplete();
    private FileSessionStore store;
    private CommandRuntimeRegistry runtimes;
    private AgentServerHandler handler;
    private Path shared;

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
                    - model_client_config:
                        model_name: model-b
                        api_base: https://api.real-provider.test/v1
                        api_key: key-b
                """);
        store = new FileSessionStore(home.resolve("sessions"));
        runtimes = new CommandRuntimeRegistry();
        RoutingAgentHandler routing = new RoutingAgentHandler((profile, request) -> {
            models.add(profile.modelName());
            return new FakeAgent();
        });
        handler = new AgentServerHandler(store, new YamlModelConfigReader(config, name -> null), routing,
                new DefaultServeOrchestrator(routing, new ActiveStreamRegistry()), runtimes, home.resolve("workspace"),
                home, null, null, released::add, EnterpriseAgentOptions.EMPTY, null);
        shared = Files.createDirectories(home.resolve("shared/my skill"));
        Files.writeString(shared.resolve("old.md"), "old");
    }

    @AfterEach
    void tearDown() {
        runtimes.close();
    }

    @Test
    void run_agentFinishes_keepsOnlyItsChangesInTheSharedDirectory() throws IOException {
        Path untouched = Files.createDirectories(home.resolve("shared/my skill-2"));
        List<Path> workspaces = new ArrayList<>();
        work = (workspace, observer) -> {
            workspaces.add(workspace);
            assertThat(workspace.resolve("1/my skill/old.md")).hasContent("old");
            Files.delete(workspace.resolve("1/my skill/old.md"));
            Files.writeString(Files.createDirectories(workspace.resolve("1/my skill/references")).resolve("new.md"),
                    "new");
            Files.writeString(workspace.resolve("scratch.txt"), "x");
            observer.onComplete();
        };

        Outcome outcome = runner().run(request(null), new Task("Work in " + shared + ", not in " + untouched
                + "; read " + shared + "/old.md", List.of("helper"), List.of(shared, untouched)));

        assertThat(outcome.error()).isEmpty();
        assertThat(shared.resolve("old.md")).doesNotExist();
        assertThat(shared.resolve("references/new.md")).hasContent("new");
        assertThat(served.get(0).getMessages()).singleElement().satisfies(message -> assertThat(message.get("content"))
                .isEqualTo("<request_context><skills_to_use><skill>helper</skill></skills_to_use></request_context>"
                        + "\n\nWork in 1/my skill, not in 2/my skill-2; read 1/my skill/old.md"));
        String session = served.get(0).getConversationId();
        assertThat(workspaces.get(0).getParent()).doesNotExist();
        assertThat(store.list(50, 0).total()).isZero();
        assertThat(home.resolve("workspace")).doesNotExist();
        assertThat(released).containsExactly(session);
        assertThat(RuntimePromptContextRegistry.get(session)).isEmpty();
    }

    @Test
    void run_agentFails_answersTheErrorAndLeavesTheSharedDirectoryAlone() {
        work = (workspace, observer) -> {
            Files.writeString(workspace.resolve("1/my skill/half.md"), "half");
            observer.onNext(new QueryChunk(QueryChunk.TYPE_ERROR, Map.of("error",
                    "connect to https://model.internal/v1?token=abc failed")));
        };

        Outcome outcome = runner().run(request(null), task());

        assertThat(outcome.isSuccess()).isFalse();
        assertThat(outcome.error()).isEqualTo("The agent run failed");
        assertThat(shared).isDirectoryContaining("glob:**old.md").isDirectoryNotContaining("glob:**half.md");
    }

    @Test
    void run_directoryBehindALink_isReadAndWritten() throws IOException {
        Path link;
        try {
            link = Files.createSymbolicLink(home.resolve("link"), home.resolve("shared"));
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available: " + unsupported.getMessage());
            return;
        }
        work = (workspace, observer) -> {
            Files.writeString(workspace.resolve("1/my skill/old.md"), "changed");
            observer.onComplete();
        };

        Outcome outcome = runner().run(request(null), new Task("In " + link.resolve("my skill") + " or "
                + shared.toRealPath(), List.of(), List.of(link.resolve("my skill"))));

        assertThat(outcome.error()).isEmpty();
        assertThat(shared.resolve("old.md")).hasContent("changed");
        assertThat(link).isSymbolicLink();
        assertThat(served.get(0).getMessages().get(0).get("content")).isEqualTo("In 1/my skill or 1/my skill");
    }

    @Test
    void run_agentLeavesALink_nothingIsWrittenBack() {
        work = (workspace, observer) -> {
            Files.writeString(workspace.resolve("1/my skill/new.md"), "new");
            Files.createSymbolicLink(workspace.resolve("1/my skill/link"), home);
            observer.onComplete();
        };

        assertThat(runner().run(request(null), task()).isSuccess()).isFalse();
        assertThat(shared).isDirectoryNotContaining("glob:**new.md");
    }

    @Test
    void run_toolNeedsAnApproval_failsWithoutAPausedTurn() {
        work = (workspace, observer) -> observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT,
                Map.of("type", "__interaction__", "tool_name", "bash", "tool_call_id", "call-1")));

        Outcome outcome = runner().run(request(null), task());

        assertThat(outcome.error()).contains("approval", "bash");
        assertThat(released).hasSize(1);
    }

    @Test
    void run_originalSessionWithAModel_usesItUnlessTheRequestNamesOne() {
        String session = String.valueOf(handler.createSession(new E2ARequestContext("session.create",
                Map.of("create_token", "t", "model_name", "model-b"), null, "r0", "", "web", false, null)).getResult()
                .get("session_id"));

        runner().run(request(session), task());
        runner().run(request(session, Map.of("model_name", "model-a")), task());
        runner().run(request(null), task());

        assertThat(models).containsExactly("model-b", "model-a", "model-a");
        // The conversation the request came from knows nothing of the run.
        assertThat(store.recentHistory(session, 10)).isEmpty();
        assertThat(store.list(50, 0).total()).isEqualTo(1);
    }

    @Test
    void run_requestOfATenant_carriesItsIdentityButNoOtherParameter() {
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("g", "b", "u");
        E2ARequestContext request = new E2ARequestContext("skills.rebuild", Map.of("mcp", List.of("x"), "answers",
                List.of()), null, "r1", "u", "web", false, Map.of("routing", Map.of("bot_id", "b")), tenant);

        assertThat(runner().run(request, task()).error()).isEmpty();

        assertThat(served.get(0).getMetadata()).containsEntry("routing", Map.of("bot_id", "b"))
                .containsEntry(AgentServerHandler.TENANT_KEY_KEY, TenantKey.of("g", "b", "u"));
        assertThat(served.get(0).getUserId()).isEqualTo("u");
        assertThat(handler.listSessions(request).getResult()).containsEntry("total", 0);
    }

    @Test
    void run_timeLimit_stopsTheAgent() {
        CountDownLatch never = new CountDownLatch(1);
        work = (workspace, observer) -> never.await();

        Outcome outcome = new SilentAgentRunner(() -> handler, Duration.ofMillis(200)).run(request(null), task());

        assertThat(outcome.error()).contains("time limit");
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void run_timeLimitAndAToolSwallowsTheInterrupt_stopsTheAgentAgain() {
        List<String> interrupts = new ArrayList<>();
        work = (workspace, observer) -> {
            while (interrupts.size() < 2) {
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException swallowed) {
                    interrupts.add("interrupt");
                }
            }
            observer.onComplete();
        };

        Outcome outcome = new SilentAgentRunner(() -> handler, Duration.ofMillis(100)).run(request(null), task());

        assertThat(outcome.error()).contains("time limit");
    }

    @Test
    void run_noModelIsConfigured_saysSo() throws IOException {
        Files.writeString(home.resolve("config/config.yaml"), "models: {}\n");

        assertThat(runner().run(request(null), task()).error()).isEqualTo("Agent model is not configured");
    }

    @Test
    void onApplicationEvent_shutdown_stopsTheRunAndRefusesTheNext() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        work = (workspace, observer) -> {
            started.countDown();
            new CountDownLatch(1).await();
        };
        SilentAgentRunner runner = runner();
        ExecutorService background = E2AExecutors.fixedPool("silent-run-", 1, 1);
        try {
            Future<Outcome> run = background.submit(() -> runner.run(request(null), task()));
            assertThat(started.await(20, TimeUnit.SECONDS)).isTrue();

            runner.onApplicationEvent(null);

            assertThat(run.get(20, TimeUnit.SECONDS).error()).contains("shutting down");
        } finally {
            background.shutdownNow();
        }
        assertThat(runner.run(request(null), task()).error()).contains("shutting down");
        assertThat(served).hasSize(1);
    }

    @Test
    void run_sharedDirectoryIsMissing_answersAnError() {
        Outcome outcome = runner().run(request(null), new Task("x", List.of(), List.of(home.resolve("absent"))));

        assertThat(outcome.isSuccess()).isFalse();
        assertThat(served).isEmpty();
    }

    private SilentAgentRunner runner() {
        return new SilentAgentRunner(() -> handler);
    }

    private Task task() {
        return new Task("Do it", List.of(), List.of(shared));
    }

    private static E2ARequestContext request(String session) {
        return request(session, Map.of());
    }

    private static E2ARequestContext request(String session, Map<String, ?> params) {
        return new E2ARequestContext("skills.create_from_knowledge", new LinkedHashMap<>(params), session, "r1",
                E2ARequestContext.ANONYMOUS_USER, "web", false, null);
    }

    /** What the fake agent does in its workspace. */
    @FunctionalInterface
    private interface Work {
        /**
         * Does the work of one turn.
         *
         * @param workspace the workspace of the run
         * @param observer receives what the agent emits, and its end
         * @throws IOException when a file cannot be read or written
         * @throws InterruptedException when the run is stopped while the agent waits
         */
        void run(Path workspace, QueryStreamObserver observer) throws IOException, InterruptedException;
    }

    /** Runs {@link #work} in the workspace of the request. */
    private final class FakeAgent implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException("only streams are used");
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            served.add(request);
            try {
                work.run(Path.of(String.valueOf(request.getMetadata().get("workspace_dir"))), observer);
            } catch (IOException error) {
                observer.onError(error);
            } catch (InterruptedException stopped) {
                observer.onError(stopped);
            }
        }
    }
}
