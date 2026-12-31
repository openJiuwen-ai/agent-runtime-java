/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.server.bootstrap.AgentServerApplication;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.SessionCreateRequest;
import com.openjiuwen.service.server.session.SessionStore;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cancels a turn while it connects an MCP server that accepts the connection and never answers. Everything between the
 * dispatcher and the server is the assembled application; only the limits below are far under the 30 seconds a
 * connect may take.
 *
 * @since 2026-12-24
 */
@SpringBootTest(classes = AgentServerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext
class ChatCancellationTest {
    @TempDir
    static Path data;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static final String TRANSPORT = "streamable-http";
    private static final long LIMIT_SECONDS = 5L;

    private static HttpServer model;

    @Autowired
    private E2ADispatcher dispatcher;

    @Autowired
    private SessionStore store;

    @DynamicPropertySource
    static void startServer(DynamicPropertyRegistry registry) throws IOException {
        model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/", exchange -> {
            boolean isStream = JSON.readTree(exchange.getRequestBody()).path("stream").asBoolean();
            String answer = "{\"id\":\"1\",\"object\":\"chat.completion\",\"model\":\"model-a\",\"choices\":["
                    + "{\"index\":0,\"" + (isStream ? "delta" : "message") + "\":{\"role\":\"assistant\","
                    + "\"content\":\"done\"},\"finish_reason\":\"stop\"}]}";
            respond(exchange, isStream ? "text/event-stream" : "application/json",
                    isStream ? "data: " + answer + "\n\ndata: [DONE]\n\n" : answer);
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

    @AfterAll
    static void stopServer() {
        model.stop(0);
    }

    @Test
    void interrupt_duringTheConnect_endsTheTurnAsCancelledAndFreesTheSession() throws Exception {
        try (SilentServer server = new SilentServer()) {
            interruptDuringTheConnect(server);
        }
    }

    private void interruptDuringTheConnect(SilentServer server) throws Exception {
        // Given: a turn that waits for a registered server.
        registerAsConnected("slow", server.url());
        String session = createSession();
        E2ARequestContext first = request("chat.send", "session_id", session, "query", "one", "mcp", List.of("slow"));
        RecordingChannel firstChannel = new RecordingChannel();
        Thread turn = new Thread(() -> dispatcher.dispatch(first, firstChannel, "connection"), "cancelled-turn");
        turn.start();
        assertThat(server.reached.await(LIMIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        // When
        RecordingChannel interrupt = new RecordingChannel();
        dispatcher.dispatch(request("chat.interrupt", "session_id", session, "intent", "supplement"), interrupt,
                "connection");

        // Then: the turn ends long before the limit of the connect, and the supplement is accepted.
        assertThat(firstChannel.closed.await(LIMIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupt.text()).contains("cancelled=true");
        RecordingChannel second = new RecordingChannel();
        E2ARequestContext supplement = request("chat.send", "session_id", session, "query", "two", "mcp", List.of());
        dispatcher.dispatch(supplement, second, "connection");
        turn.join(TimeUnit.SECONDS.toMillis(LIMIT_SECONDS));

        assertThat(turn.isAlive()).isFalse();
        assertThat(second.closed.await(LIMIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(second.text()).contains("done").doesNotContain("SESSION_BUSY", "chat.error");
        assertThat(firstChannel.text()).doesNotContain("chat.error", "capability unavailable");
        assertThat(statusOf(session, first)).isEqualTo("cancelled");
        assertThat(statusOf(session, supplement)).isEqualTo("complete");
        assertThat(store.get(session).orElseThrow().isProcessing()).isFalse();
    }

    private String statusOf(String session, E2ARequestContext request) {
        List<HistoryRecord> closing = store.recentHistory(session, 50).stream()
                .filter(record -> (request.requestId() + ":assistant").equals(record.id())).toList();
        assertThat(closing).hasSize(1);
        assertThat(closing.get(0).eventPayload()).doesNotContainKey("error");
        return closing.get(0).terminalStatus();
    }

    private String createSession() {
        return store.create(new SessionCreateRequest("token", "web", "", "",
                "agent", "work", "", "", "")).metadata().sessionId();
    }

    /**
     * Registers a server and records it as connected, as if this process had been restarted since.
     *
     * @param name the name to register the server under
     * @param url the url of the server
     * @throws Exception if the registration does not finish within the limit of the test or the state file cannot be
     *         handled
     */
    private void registerAsConnected(String name, String url) throws Exception {
        RecordingChannel channel = new RecordingChannel();
        dispatcher.dispatch(request("mcp.register_custom", "name", name, "transport", TRANSPORT, "url", url), channel,
                "connection");
        assertThat(channel.closed.await(LIMIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        Path state = ExtensionPaths.personal(data).mcpDirectory().resolve("state.json");
        ObjectNode content = (ObjectNode) JSON.readTree(state.toFile());
        ((ObjectNode) content.at("/mcp/" + name)).put("state", "connected");
        JSON.writeValue(state.toFile(), content);
    }

    private static E2ARequestContext request(String method, Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return new E2ARequestContext(method, params, params.get("session_id") instanceof String id ? id : null,
                "req-" + REQUESTS.incrementAndGet(), E2ARequestContext.ANONYMOUS_USER, "web", true, Map.of());
    }

    private static void respond(HttpExchange exchange, String type, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /** The transport end of a request; the dispatcher writes to it from its own threads. */
    private static final class RecordingChannel implements ResponseChannel {
        private final List<String> frames = new CopyOnWriteArrayList<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        @Override
        public void send(E2AResponse response) {
            frames.add(response.body().toString());
        }

        @Override
        public void close() {
            closed.countDown();
        }

        private String text() {
            return String.join("\n", frames);
        }
    }

    /** Accepts connections and never answers. */
    private static final class SilentServer implements AutoCloseable {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final List<Socket> accepted = new CopyOnWriteArrayList<>();
        private final ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());

        private SilentServer() throws IOException {
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        accepted.add(socket.accept());
                        reached.countDown();
                    }
                } catch (IOException closed) {
                    // The test has ended.
                    reached.countDown();
                }
            }, "silent-server");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        private String url() {
            return "http://127.0.0.1:" + socket.getLocalPort() + "/mcp";
        }

        @Override
        public void close() throws IOException {
            socket.close();
            for (Socket connection : accepted) {
                connection.close();
            }
        }
    }
}
