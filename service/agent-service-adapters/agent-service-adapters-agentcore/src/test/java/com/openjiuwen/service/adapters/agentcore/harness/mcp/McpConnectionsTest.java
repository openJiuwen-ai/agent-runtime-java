/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.service.adapters.agentcore.external.CoreProviderRegistrySnapshot;
import com.openjiuwen.service.adapters.agentcore.external.DefaultAgentCoreMcpClientDecoratorFactory;
import com.openjiuwen.service.adapters.agentcore.external.DefaultExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.StdioMcpServerMain.Behaviour;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tests {@link McpConnections} against real servers: a child process and an HTTP server on the loopback interface.
 *
 * @since 2026-12-23
 */
@Timeout(120)
@ExtendWith(OutputCaptureExtension.class)
class McpConnectionsTest {
    private static final String PRIVATE_TAG = "harness.mcp.private";
    private static final ModelDefinition MODEL = new ModelDefinition("openai", "key", "http://127.0.0.1:1/v1",
            "test-model", true);
    private static final String SECRET = "s3cr3t-value";

    @TempDir
    Path directory;

    private final McpConnections connections = new McpConnections();
    private final AtomicLong workspaces = new AtomicLong();
    private LoopbackMcpServer remote;
    private Path journal;

    @BeforeEach
    void startServer() throws IOException {
        remote = new LoopbackMcpServer();
        journal = directory.resolve("journal");
    }

    @AfterEach
    void stop() {
        connections.close();
        remote.close();
        assertThat(registered()).as("nothing stays in agent-core").isEmpty();
    }

    @Test
    void connect_sameDefinitionTwice_startsOneProcessAndReturnsTheOriginalNames() throws IOException {
        List<McpToolInfo> tools = connections.connect("", stdio(null));

        assertThat(tools).extracting(McpToolInfo::name).containsExactly("echo", "env", "hang", "files.read");
        assertThat(tools.get(0).description()).isEqualTo("Repeats the text");
        assertThat(connections.connect("", stdio(null))).isEqualTo(tools);
        assertThat(connections.tools("", "notes")).isEqualTo(tools);
        assertThat(connections.tools("other", "notes")).isEmpty();
        assertThat(processes()).hasSize(1);
    }

    @Test
    void connect_sameServerInTwoScopes_connectsEachOnItsOwn() {
        connections.connect("tenant-a", remote.spec("web"));
        connections.connect("tenant-b", remote.spec("web"));
        connections.disconnect("tenant-a", "web");

        assertThat(connections.tools("tenant-a", "web")).isEmpty();
        assertThat(connections.tools("tenant-b", "web")).hasSize(1);
        assertThat(registered()).hasSize(1);
    }

    @Test
    void connect_editedDefinition_newTurnsUseTheNewOneAndTheOldOneEndsWithItsLastTurn() throws Exception {
        McpServerSpec edited = StdioMcpServerMain.spec("notes", journal, Behaviour.NORMAL, Map.of("SECRET", "new"),
                null);
        McpLease running = connections.acquire("", List.of(stdio(null)));
        String oldId = registered().get(0).getServerId();

        connections.connect("", edited);

        assertThat(call(oldId, "env")).contains("null");
        assertThat(registered()).hasSize(2);
        running.close();
        awaitEnd(processes().get(0));
        assertThat(registered()).hasSize(1);
        assertThat(call(registered().get(0).getServerId(), "env")).contains("new");
    }

    @Test
    void disconnect_turnsStillUseTheServer_closesWithTheLastLeaseOnly() throws Exception {
        McpLease first = connections.acquire("", List.of(stdio(null)));
        McpLease second = connections.acquire("", List.of(stdio(null)));
        String id = registered().get(0).getServerId();

        connections.disconnect("", "notes");
        assertThat(connections.tools("", "notes")).isEmpty();
        first.close();
        first.close();
        assertThat(call(id, "echo")).contains("echo:hello");

        second.close();
        awaitEnd(processes().get(0));
        assertThat(registered()).isEmpty();
    }

    @Test
    void connect_afterDisconnectWhileATurnStillRuns_opensASecondConnection() throws Exception {
        McpLease running = connections.acquire("", List.of(stdio(null)));
        connections.disconnect("", "notes");

        connections.connect("", stdio(null));

        assertThat(processes()).hasSize(2);
        running.close();
        awaitEnd(processes().get(0));
        assertThat(call(registered().get(0).getServerId(), "echo")).contains("echo:hello");
    }

    @Test
    void acquireAvailable_brokenServer_isLeftOutAndTriedAgainLater() throws Exception {
        AtomicLong now = new AtomicLong();
        try (McpConnections owner = new McpConnections(now::get);
                McpLease lease = owner.acquireAvailable("t", List.of(new McpServerSpec("gone",
                        McpServerSpec.STREAMABLE_HTTP, "", List.of(), Map.of(), "http://127.0.0.1:1/mcp", Map.of(),
                        null), remote.spec("web")))) {
            assertThat(lease.missing()).containsExactly("gone");
            assertThat(owner.tools("t", "web")).hasSize(1);
            assertThat(lease.isCurrent()).isTrue();

            now.addAndGet(Duration.ofSeconds(1).toNanos());

            assertThat(lease.isCurrent()).isFalse();
        }
    }

    @Test
    void isCurrent_serverEndsOrIsReplaced_turnsFalse() throws Exception {
        McpLease child = connections.acquireAvailable("", List.of(stdio(null)));
        McpLease web = connections.acquireAvailable("", List.of(remote.spec("web")));
        assertThat(child.isCurrent()).isTrue();
        assertThat(McpLease.of(web, child).isCurrent()).isTrue();

        ProcessHandle process = processes().get(0);
        process.destroyForcibly();
        process.onExit().get(10, TimeUnit.SECONDS);
        connections.disconnect("", "web");

        assertThat(child.isCurrent()).isFalse();
        assertThat(web.isCurrent()).isFalse();
        assertThat(McpLease.of(McpLease.none(), web).isCurrent()).isFalse();
        child.close();
        web.close();
        assertThat(web.isCurrent()).isFalse();
    }

    @Test
    void disconnect_unknownServer_isIgnored() {
        connections.disconnect("", "nobody");

        assertThat(connections.tools("", "nobody")).isEmpty();
    }

    @Test
    void acquire_twoOfThreeServersFail_namesBothAndLeasesNothing() throws Exception {
        McpServerSpec missing = new McpServerSpec("missing", McpServerSpec.STDIO, "no-such-program-here", null, null,
                null, null, null);
        McpServerSpec refused = LoopbackMcpServer.remote("refused", McpServerSpec.STREAMABLE_HTTP,
                "http://127.0.0.1:1/mcp", null, null);

        assertThatThrownBy(() -> connections.acquire("", List.of(missing, stdio(null), refused)))
                .isInstanceOf(McpUnavailableException.class)
                .hasMessage("Requested MCP capability unavailable: missing, refused");

        connections.disconnect("", "notes");
        awaitEnd(processes().get(0));
    }

    @Test
    void acquire_childProcessDied_startsItAgain() throws Exception {
        connections.connect("", stdio(null));
        ProcessHandle child = processes().get(0);
        child.destroyForcibly();
        awaitEnd(child);

        try (McpLease lease = connections.acquire("", List.of(stdio(null)))) {
            assertThat(processes()).hasSize(2);
            assertThat(registered()).hasSize(1);
            assertThat(call(registered().get(0).getServerId(), "echo")).contains("echo:hello");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acquire_aCallTimedOutWhileTheTurnStillRuns_theNextTurnGetsANewChild(boolean isDecorated) throws Exception {
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture()) {
            if (isDecorated) {
                decorate(new AgentCoreExternalProperties());
            }
            McpLease running = connections.acquire("", List.of(stdio(null)));
            String id = registered().get(0).getServerId();
            assertThatThrownBy(() -> tool(id, "hang").invoke(Map.of("text", "x"), Map.of("timeout", 1)))
                    .isInstanceOf(RuntimeException.class);

            try (McpLease next = connections.acquire("", List.of(stdio(null)))) {
                assertThat(processes()).hasSize(2);
                String fresh = registered().stream().map(McpServerConfig::getServerId)
                        .filter(other -> !other.equals(id)).findFirst().orElseThrow();
                assertThat(call(fresh, "echo")).contains("echo:hello");
            }
            running.close();
            awaitEnd(processes().get(0));
        }
    }

    @Test
    void acquire_aCallWasInterrupted_theNextTurnDoesNotWaitForIt() throws Exception {
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture()) {
            decorate(new AgentCoreExternalProperties());
            McpLease stopped = connections.acquire("", List.of(stdio(null)));
            String id = registered().get(0).getServerId();
            boolean[] isFlagKept = new boolean[1];
            Thread turn = new Thread(() -> {
                Throwable error = catchThrowable(() -> call(id, "hang"));
                isFlagKept[0] = error != null && Thread.currentThread().isInterrupted();
            }, "mcp-test-stopped");
            turn.start();
            awaitUntil(() -> Files.readString(journal).contains("call hang"));
            turn.interrupt();
            turn.join();
            stopped.close();

            long start = System.nanoTime();
            connections.acquire("", List.of(stdio(null))).close();

            assertThat(isFlagKept[0]).isTrue();
            assertThat(processes()).hasSize(2);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(25));
            awaitEnd(processes().get(0));
        }
    }

    @Test
    void acquire_theServerReportedAnError_keepsTheConnection() throws Exception {
        connections.connect("", stdio(null));
        String id = registered().get(0).getServerId();
        assertThatThrownBy(() -> tool(id, "echo").invoke(Map.of("text", "fail"), Map.of()))
                .isInstanceOf(RuntimeException.class);

        connections.acquire("", List.of(stdio(null))).close();

        assertThat(registered()).extracting(McpServerConfig::getServerId).containsExactly(id);
    }

    @Test
    void disconnect_whileAnotherThreadChecksTheServer_theCheckEndsAtOnce() throws Exception {
        connections.connect("", remote.spec("web"));
        remote.delayMillis = 60_000;
        FutureTask<McpConnectException> check = start(() -> failure(remote.spec("web")));
        awaitUntil(() -> remote.count("tools/list") == 2);
        long start = System.nanoTime();

        connections.disconnect("", "web");

        assertThat(check.get().code()).isEqualTo("MCP_CONNECT_FAILED");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }

    @Test
    void acquire_anotherTurnUsesTheServer_sendsNoCheck() {
        try (McpLease first = connections.acquire("", List.of(remote.spec("web")))) {
            connections.acquire("", List.of(remote.spec("web"))).close();
            assertThat(remote.count("tools/list")).isEqualTo(1);
        }
        connections.acquire("", List.of(remote.spec("web"))).close();

        assertThat(remote.count("initialize")).isEqualTo(1);
        assertThat(remote.count("tools/list")).isEqualTo(2);
    }

    @Test
    void acquire_connectionsUnusedForHalfAnHour_areClosedButNotThoseInUse() {
        AtomicLong now = new AtomicLong();
        try (McpConnections owner = new McpConnections(now::get)) {
            McpLease running = owner.acquire("", List.of(remote.spec("running")));
            owner.connect("", remote.spec("idle"));
            owner.connect("", remote.spec("recent"));
            now.addAndGet(Duration.ofMinutes(20).toNanos());
            owner.connect("", remote.spec("recent"));
            now.addAndGet(Duration.ofMinutes(10).toNanos());

            owner.connect("", remote.spec("other"));

            assertThat(registered()).extracting(McpServerConfig::getServerName)
                    .containsExactlyInAnyOrder("running", "recent", "other");
            assertThat(owner.tools("", "idle")).isEmpty();
            running.close();
            owner.connect("", remote.spec("other"));
            assertThat(owner.tools("", "running")).as("the end of a turn counts as use").isNotEmpty();
            owner.acquire("", List.of(remote.spec("idle"))).close();
            assertThat(owner.tools("", "idle")).isNotEmpty();
        }
    }

    @Test
    void acquire_agentCoreDroppedTheServer_connectsAgain() {
        connections.connect("", remote.spec("web"));
        String id = registered().get(0).getServerId();
        Runner.resourceMgr().removeMcpServer(id, null, null, null, true);

        connections.acquire("", List.of(remote.spec("web"))).close();

        assertThat(registered()).hasSize(1).extracting(McpServerConfig::getServerId).doesNotContain(id);
    }

    @Test
    void acquire_openRemoteServerIsGone_isReportedBeforeTheTurnStarts() {
        connections.connect("", remote.spec("web"));
        remote.close();

        assertThatThrownBy(() -> connections.acquire("", List.of(remote.spec("web"))))
                .isInstanceOf(McpUnavailableException.class);
        assertThat(connections.tools("", "web")).isEmpty();
    }

    @Test
    void acquire_severalTurnsAtOnce_connectOnce() throws Exception {
        remote.hold = new CountDownLatch(1);
        List<FutureTask<McpLease>> turns = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            turns.add(start(() -> connections.acquire("", List.of(remote.spec("web")))));
        }
        awaitUntil(() -> connections.waiting("", "web") == 4);
        remote.hold.countDown();
        for (FutureTask<McpLease> turn : turns) {
            turn.get().close();
        }

        assertThat(remote.count("initialize")).isEqualTo(1);
    }

    @Test
    void connect_severalThreadsAtOnce_allGetTheToolsOfOneConnection() throws Exception {
        remote.hold = new CountDownLatch(1);
        List<FutureTask<List<McpToolInfo>>> calls = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            calls.add(start(() -> connections.connect("", remote.spec("web"))));
        }
        awaitUntil(() -> connections.waiting("", "web") == 6);
        remote.hold.countDown();
        for (FutureTask<List<McpToolInfo>> call : calls) {
            assertThat(call.get()).extracting(McpToolInfo::name).containsExactly("echo");
        }

        assertThat(remote.count("initialize")).isEqualTo(1);
        assertThat(registered()).hasSize(1);
    }

    @Test
    void acquire_turnsWaitForAnAttemptThatFails_shareTheFailureAndTheNextTurnTriesAgain() throws Exception {
        remote.failure = 500;
        remote.hold = new CountDownLatch(1);
        List<Thread> turns = new ArrayList<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread thread = new Thread(() -> failures.add(catchThrowable(
                    () -> connections.acquire("", List.of(remote.spec("web"))))), "mcp-test-waiting");
            turns.add(thread);
            thread.start();
        }
        awaitUntil(() -> connections.waiting("", "web") == 4);
        remote.hold.countDown();
        for (Thread thread : turns) {
            thread.join();
        }

        assertThat(failures).hasSize(4).allMatch(McpUnavailableException.class::isInstance);
        assertThat(remote.count("initialize")).as("one attempt and its diagnosis").isEqualTo(2);
        remote.failure = 0;
        connections.acquire("", List.of(remote.spec("web"))).close();
    }

    @Test
    void connect_serverIsSlow_neitherAgentsNorOtherServersNorDisconnectWait() throws Exception {
        remote.hold = new CountDownLatch(1);
        FutureTask<List<McpToolInfo>> slow = start(() -> connections.connect("", remote.spec("web")));
        remote.arrived.await();

        HarnessAgentFactory.build(MODEL, directory.resolve("workspace")).close();
        connections.connect("", stdio(null));
        connections.disconnect("", "web");
        assertThat(slow.isDone()).isFalse();
        remote.hold.countDown();

        assertThatThrownBy(slow::get).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(McpConnectException.class).hasFieldOrPropertyWithValue("code",
                        "MCP_CONNECT_FAILED");
        assertThat(connections.tools("", "web")).isEmpty();
        assertThat(registered()).extracting(McpServerConfig::getServerName).containsExactly("notes");
    }

    @ParameterizedTest
    @CsvSource({"stdio, true", "stdio, false", "sse, true", "sse, false", "streamable-http, true",
            "streamable-http, false"})
    void acquire_interruptedWhileAServerNeverAnswers_stopsAtOnce(String transport, boolean isDecorated)
            throws Exception {
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture();
                ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            if (isDecorated) {
                decorate(new AgentCoreExternalProperties());
            }
            boolean isStdio = McpServerSpec.STDIO.equals(transport);
            McpServerSpec server = isStdio ? StdioMcpServerMain.spec("slow", journal, Behaviour.SILENT)
                    : LoopbackMcpServer.remote("slow", transport, "http://127.0.0.1:" + silent.getLocalPort() + "/mcp",
                            null, null);

            assertStopsAtOnce(server, () -> isStdio ? !processes().isEmpty() : isAccepted(silent));

            for (ProcessHandle child : processes()) {
                awaitEnd(child);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"stdio, true", "stdio, false", "sse, true", "sse, false", "streamable-http, true",
            "streamable-http, false"})
    void acquire_interruptedWhileAnOpenServerIsChecked_stopsAtOnce(String transport, boolean isDecorated)
            throws Exception {
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture()) {
            if (isDecorated) {
                decorate(new AgentCoreExternalProperties());
            }
            boolean isStdio = McpServerSpec.STDIO.equals(transport);
            McpServerSpec server = isStdio ? StdioMcpServerMain.spec("slow", journal, Behaviour.LISTS_ONCE)
                    : LoopbackMcpServer.remote("slow", transport,
                            remote.url(McpServerSpec.SSE.equals(transport) ? "/sse" : "/mcp"), null, null);
            connections.connect("", server);
            remote.delayMillis = 60_000;

            assertStopsAtOnce(server, () -> isStdio ? Files.readString(journal).contains("list again")
                    : remote.count("tools/list") == 2);
        }
    }

    /** Interrupts a turn that needs a server and a second one, once the first one has a request it does not answer. */
    private void assertStopsAtOnce(McpServerSpec server, Callable<Boolean> isAsked) throws Exception {
        boolean[] isFlagKept = new boolean[1];
        FutureTask<Throwable> task = new FutureTask<>(() -> {
            Throwable error = catchThrowable(() -> connections.acquire("", List.of(server, remote.spec("next"))));
            isFlagKept[0] = Thread.currentThread().isInterrupted();
            return error;
        });
        Thread turn = new Thread(task, "mcp-test-stopped");
        turn.start();
        awaitUntil(isAsked);
        long start = System.nanoTime();
        turn.interrupt();

        assertThat(task.get()).isInstanceOf(McpUnavailableException.class).hasMessageEndingWith(": slow");
        // Less than the 10 seconds a needless diagnosis would take.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
        assertThat(isFlagKept[0]).isTrue();
        assertThat(connections.tools("", "next")).isEmpty();
    }

    private static boolean isAccepted(ServerSocket server) throws IOException {
        // The socket stays open without an answer until the test ends.
        server.accept();
        return true;
    }

    @ParameterizedTest
    @CsvSource({"streamable-http, 401, MCP_AUTH_REJECTED", "streamable-http, 403, MCP_AUTH_REJECTED",
            "streamable-http, 500, MCP_HTTP_ERROR", "sse, 401, MCP_AUTH_REJECTED", "sse, 404, MCP_HTTP_ERROR"})
    void connect_serverAnswersWithAnError_reportsTheStatusAndNoSecret(String transport, int status, String code,
            CapturedOutput output) {
        remote.failure = status;
        String path = McpServerSpec.SSE.equals(transport) ? "/sse" : "/mcp";

        McpConnectException error = failure(LoopbackMcpServer.remote("web", transport,
                remote.url(path) + "?key=" + SECRET, Map.of("Authorization", "Bearer " + SECRET), null));

        assertThat(error.code()).isEqualTo(code);
        assertThat(error.details()).isEqualTo(
                "MCP_HTTP_ERROR".equals(code) ? Map.of("status", String.valueOf(status)) : Map.of());
        assertNoSecret(error);
        assertThat(output.getAll()).doesNotContain(SECRET);
    }

    @ParameterizedTest
    @ValueSource(strings = {McpServerSpec.SSE, McpServerSpec.STREAMABLE_HTTP})
    void connect_nobodyListens_isUnreachable(String transport) {
        McpConnectException error = failure(
                LoopbackMcpServer.remote("web", transport, "http://127.0.0.1:1/mcp?key=" + SECRET, null, null));

        assertThat(error.code()).isEqualTo("MCP_UNREACHABLE");
        assertNoSecret(error);
    }

    @ParameterizedTest
    @ValueSource(strings = {McpServerSpec.SSE, McpServerSpec.STREAMABLE_HTTP})
    void connect_serverNeverAnswers_timesOutWithinItsLimit(String transport) throws IOException {
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            long start = System.nanoTime();
            McpConnectException error = failure(LoopbackMcpServer.remote("web", transport,
                    "http://127.0.0.1:" + silent.getLocalPort() + "/mcp", null, Duration.ofSeconds(1)));

            assertThat(error.code()).isEqualTo("MCP_CONNECT_TIMEOUT");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
        }
    }

    @Test
    void connect_childNeverAnswers_timesOutAndEndsTheChild() throws Exception {
        McpConnectException error = failure(StdioMcpServerMain.spec("notes", journal, Behaviour.SILENT, Map.of(),
                Duration.ofSeconds(2)));

        assertThat(error.code()).isEqualTo("MCP_CONNECT_TIMEOUT");
        // On a busy machine the child is ended before it has written its first line.
        for (ProcessHandle child : processes()) {
            awaitEnd(child);
        }
    }

    @Test
    void connect_childEndsAtOnce_isAFailedHandshakeWithoutWhatItPrinted() {
        McpConnectException error = failure(StdioMcpServerMain.spec("notes", journal, Behaviour.CRASH,
                Map.of("SECRET", SECRET), null));

        assertThat(error.code()).isEqualTo("MCP_HANDSHAKE_FAILED");
        assertNoSecret(error);
    }

    @Test
    void connect_programDoesNotExist_namesTheCommand() {
        for (String command : List.of("no-such-program-here", directory.resolve("absent").toString())) {
            McpConnectException error = failure(new McpServerSpec("notes", McpServerSpec.STDIO, command, null, null,
                    null, null, null));

            assertThat(error.code()).isEqualTo("MCP_COMMAND_NOT_FOUND");
            assertThat(error.details()).isEqualTo(Map.of("command", command));
        }
    }

    @Test
    void connect_definitionCannotWork_isInvalidWithoutRepeatingIt(CapturedOutput output) {
        String http = McpServerSpec.STREAMABLE_HTTP;
        List<McpServerSpec> invalid = List.of(
                LoopbackMcpServer.remote("web", http, "", null, null),
                LoopbackMcpServer.remote("web", http, remote.url("/mcp") + "?key=" + SECRET + "100%", null, null),
                LoopbackMcpServer.remote("web", http, remote.url("/mcp") + "?" + SECRET, null, null),
                LoopbackMcpServer.remote("web", http, remote.url("/mcp") + "?k=" + SECRET + "&k=2", null, null),
                LoopbackMcpServer.remote("web", http, "http://user:" + SECRET + "@host/mcp", null, null),
                LoopbackMcpServer.remote("web", http, "http://host/ " + SECRET, null, null),
                LoopbackMcpServer.remote("web", McpServerSpec.SSE, "ftp://host/" + SECRET, null, null),
                LoopbackMcpServer.remote("web", http, remote.url("/mcp"), Map.of("X-Key", SECRET + "\n"), null),
                LoopbackMcpServer.remote("web", "carrier-pigeon", remote.url("/mcp"), null, null),
                LoopbackMcpServer.remote(" ", http, remote.url("/mcp"), null, null),
                new McpServerSpec("notes", McpServerSpec.STDIO, " ", null, null, null, null, null));

        assertThat(invalid).allSatisfy(spec -> {
            McpConnectException error = failure(spec);
            assertThat(error.code()).isEqualTo("MCP_INVALID_CONFIG");
            assertNoSecret(error);
        });
        assertThat(invalid).allSatisfy(spec -> assertThatThrownBy(() -> connections.acquire("", List.of(spec)))
                .isInstanceOf(McpUnavailableException.class));
        assertThat(remote.requests).isEmpty();
        assertThat(output.getAll()).doesNotContain(SECRET);
    }

    @Test
    void connect_limitLongerThanTheDeploymentPolicy_isHonouredUnlessAnEntryNamesTheServer() {
        AgentCoreExternalProperties properties = new AgentCoreExternalProperties();
        properties.getMcp().setTimeoutMs(200);
        AgentCoreExternalProperties.McpServer entry = new AgentCoreExternalProperties.McpServer();
        entry.setServerName("listed");
        entry.setServerPath("http://127.0.0.1:1/mcp");
        properties.getMcp().setServers(List.of(entry));
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture()) {
            decorate(properties);
            remote.initializeDelayMillis = 600;
            connections.connect("", remote("web", Duration.ofSeconds(60)));

            assertThat(failure(remote("without-limit", null)).code()).isEqualTo("MCP_CONNECT_TIMEOUT");
            assertThat(failure(remote("listed", Duration.ofSeconds(60))).code()).isEqualTo("MCP_CONNECT_TIMEOUT");
        }
    }

    @Test
    void connect_programNeedsLongerThanTheDeploymentPolicy_isWaitedFor() {
        AgentCoreExternalProperties properties = new AgentCoreExternalProperties();
        // Shorter than the start of any Java program.
        properties.getMcp().setTimeoutMs(1);
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture()) {
            decorate(properties);

            assertThat(connections.connect("", stdio(null))).isNotEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"streamable-http, /mcp", "sse, /sse"})
    void connect_serverStartsSlowly_laterCallsStillGetTheWholeLimit(String transport, String path) throws Exception {
        remote.initializeDelayMillis = 3000;
        connections.connect("", LoopbackMcpServer.remote("web", transport, remote.url(path), null,
                Duration.ofSeconds(5)));
        remote.delayMillis = 3000;

        assertThat(call(registered().get(0).getServerId(), "echo")).contains("echo:hello");
    }

    @Test
    void limits_defaultsAndConfiguredValues() {
        McpServerSpec web = remote.spec("web");

        assertThat(McpConnector.connectLimitOf(stdio(null))).isEqualTo(Duration.ofSeconds(100));
        assertThat(McpConnector.limitOf(stdio(null))).isEqualTo(Duration.ofSeconds(30));
        assertThat(McpConnector.connectLimitOf(web)).isEqualTo(Duration.ofSeconds(30));
        assertThat(McpConnector.connectLimitOf(stdio(Duration.ofSeconds(120)))).isEqualTo(Duration.ofSeconds(120));
        assertThat(McpConnector.limitOf(stdio(Duration.ofSeconds(120)))).isEqualTo(Duration.ofSeconds(120));
        assertThat(McpConnector.limitOf(remote("web", Duration.ofDays(1)))).isEqualTo(Duration.ofSeconds(600));
    }

    @ParameterizedTest
    @CsvSource({"streamable-http, /mcp", "sse, /sse"})
    void connect_addressWithAKeyAndHeaders_reachTheServerButNotTheLog(String transport, String path,
            CapturedOutput output) {
        connections.connect("", LoopbackMcpServer.remote("web", transport, remote.url(path) + "?key=" + SECRET + "&n=1",
                Map.of("Authorization", "Bearer " + SECRET), null));

        assertThat(remote.requests).allMatch(request -> request.contains("Bearer " + SECRET));
        assertThat(remote.requests.get(0)).contains("key=" + SECRET).contains("n=1");
        assertThat(output.getAll()).doesNotContain(SECRET);
        McpServerConfig visible = registered().get(0);
        assertThat(visible.getAuthHeaders()).isEmpty();
        assertThat(visible.getServerPath()).isEqualTo("web");
    }

    @ParameterizedTest
    @CsvSource({"streamable-http, /mcp", "sse, /sse"})
    void connect_escapedQuery_isNotEscapedTwice(String transport, String path) {
        connections.connect("", LoopbackMcpServer.remote("web", transport, remote.url(path) + "?key=a%2Fb%3D", null,
                null));

        assertThat(remote.requests).filteredOn(request -> request.contains(path)).isNotEmpty()
                .allMatch(request -> URI.create(request.split(" ")[1]).getQuery().equals("key=a/b="));
    }

    @Test
    void connect_afterRegisterToWithoutRunnerConfig_callsRunThroughTheDecoratingClient() {
        List<String> decorated = new ArrayList<>();
        try (CoreProviderRegistrySnapshot ignored = CoreProviderRegistrySnapshot.capture()) {
            new DefaultExternalSvcAdapterRegistrar(new AgentCoreExternalProperties(), (config, client, policy) -> {
                decorated.add(config.getServerName());
                return client;
            }).registerTo(null);

            connections.connect("", remote.spec("web"));

            assertThat(decorated).containsExactly("web");
        }
    }

    @Test
    void close_turnStillRuns_endsEverythingAndRefusesNewServers() throws Exception {
        McpLease running = connections.acquire("", List.of(stdio(null)));

        connections.close();

        awaitEnd(processes().get(0));
        assertThat(registered()).isEmpty();
        running.close();
        assertThat(failure(stdio(null)).code()).isEqualTo("MCP_CONNECT_FAILED");
        assertThat(processes()).hasSize(1);
    }

    @Test
    void allOperations_concurrently_neverLoseALeasedConnectionOrLeakOne() throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        List<McpServerSpec> versions = List.of(remote.spec("web"), LoopbackMcpServer.remote("web",
                McpServerSpec.STREAMABLE_HTTP, remote.url("/mcp"), Map.of("X-Version", "2"), null),
                remote.spec("docs"));
        List<FutureTask<Integer>> workers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            workers.add(start(() -> {
                int turns = 0;
                while (System.nanoTime() < end) {
                    McpServerSpec spec = versions.get(ThreadLocalRandom.current().nextInt(versions.size()));
                    if (ThreadLocalRandom.current().nextInt(4) == 0) {
                        connections.disconnect("", spec.name());
                    } else {
                        turns += turn(spec);
                    }
                }
                return turns;
            }));
        }
        int turns = 0;
        for (FutureTask<Integer> worker : workers) {
            turns += worker.get();
        }

        assertThat(turns).isPositive();
        assertThat(registered()).as("at most one connection per server is left").hasSizeLessThanOrEqualTo(2);
        connections.disconnect("", "web");
        connections.disconnect("", "docs");
        assertThat(registered()).isEmpty();
    }

    @Test
    void close_whileTurnsStart_leavesNoConnection() throws Exception {
        for (int round = 0; round < 40; round++) {
            McpConnections owner = new McpConnections();
            List<FutureTask<Boolean>> turns = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String name = "web" + i % 2;
                turns.add(start(() -> {
                    try (McpLease lease = owner.acquire("", List.of(remote.spec(name)))) {
                        return true;
                    } catch (McpUnavailableException closed) {
                        return false;
                    }
                }));
            }
            if (round % 2 == 0) {
                turns.get(0).get();
            }
            owner.close();
            for (FutureTask<Boolean> turn : turns) {
                turn.get();
            }
            assertThat(registered()).isEmpty();
        }
    }

    /**
     * Takes a lease and checks that its connection stays usable until it is closed. Every turn works in a workspace of
     * its own: the turns of the concurrent test start and end at the same time, and one directory cannot be
     * initialized by one turn while another turn is releasing it.
     *
     * @param spec the server to take the lease of
     * @return 1 if the tool of the server was called through the lease, 0 if the server had gone by the time the lease
     *         was taken
     * @throws Exception if the lease cannot be taken or the agent cannot be built
     */
    private int turn(McpServerSpec spec) throws Exception {
        McpLease lease;
        try {
            lease = connections.acquire("", List.of(spec));
        } catch (McpUnavailableException disconnectedMeanwhile) {
            return 0;
        }
        try (lease; DeepAgent agent = HarnessAgentFactory.build(MODEL,
                Files.createDirectories(directory.resolve("workspace-" + workspaces.incrementAndGet())),
                HarnessOptions.builder().mcpLease(lease).build(), List.of())) {
            Object card = agent.getAgent().getAbilityManager().get("mcp_" + spec.name() + "_echo").orElseThrow();
            String toolId = ((ToolCard) card).getId();
            assertThat(String.valueOf(Runner.resourceMgr().getTool(toolId).invoke(Map.of("text", "hello"), Map.of())))
                    .contains("echo:hello");
        }
        return 1;
    }

    private McpServerSpec stdio(Duration timeout) {
        return StdioMcpServerMain.spec("notes", journal, Behaviour.NORMAL, Map.of(), timeout);
    }

    private McpServerSpec remote(String name, Duration timeout) {
        return LoopbackMcpServer.remote(name, McpServerSpec.STREAMABLE_HTTP, remote.url("/mcp"), null, timeout);
    }

    private McpConnectException failure(McpServerSpec spec) {
        return catchThrowableOfType(McpConnectException.class, () -> connections.connect("", spec));
    }

    private static <T> FutureTask<T> start(Callable<T> work) {
        FutureTask<T> task = new FutureTask<>(work);
        Thread thread = new Thread(task, "mcp-test-turn");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    /** Waits for something another thread or process does. The limit only ends a broken run. */
    private static void awaitUntil(Callable<Boolean> condition) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.call()) {
            assertThat(System.nanoTime()).as("time is up").isLessThan(end);
            TimeUnit.MILLISECONDS.sleep(5);
        }
    }

    private static void decorate(AgentCoreExternalProperties properties) {
        new DefaultExternalSvcAdapterRegistrar(properties, new DefaultAgentCoreMcpClientDecoratorFactory())
                .registerTo(null);
    }

    private static List<McpServerConfig> registered() {
        return Runner.resourceMgr().listMcpServers(PRIVATE_TAG);
    }

    private static String call(String serverId, String tool) throws Exception {
        return String.valueOf(tool(serverId, tool).invoke(Map.of("text", "hello"), Map.of()));
    }

    private static Tool tool(String serverId, String tool) {
        String toolId = Runner.resourceMgr().getMcpToolIds(serverId).stream().filter(id -> id.endsWith("." + tool))
                .findFirst().orElseThrow();
        return Runner.resourceMgr().getTool(toolId);
    }

    /** @return the child processes in the order of their start */
    private List<ProcessHandle> processes() throws IOException {
        if (!Files.exists(journal)) {
            return List.of();
        }
        return Files.readAllLines(journal).stream().filter(line -> line.startsWith("start "))
                .map(line -> ProcessHandle.of(Long.parseLong(line.substring("start ".length()))).orElse(null))
                .toList();
    }

    private static void awaitEnd(ProcessHandle process) throws Exception {
        if (process != null) {
            process.onExit().get(10, TimeUnit.SECONDS);
        }
    }

    private static void assertNoSecret(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            assertThat(String.valueOf(current.getMessage())).doesNotContain(SECRET);
        }
    }
}
