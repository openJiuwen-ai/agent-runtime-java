/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * An MCP server on the loopback interface, with the streamable HTTP transport at {@code /mcp} and the older event
 * stream transport at {@code /sse}. It offers the tool {@code echo}.
 *
 * @since 2026-12-23
 */
final class LoopbackMcpServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Requests as {@code <method> <path and query> <Authorization header> <MCP method>}. */
    final List<String> requests = new CopyOnWriteArrayList<>();

    /** Status every request gets instead of an answer, 0 to answer. */
    volatile int failure;

    /** Counted down when the first {@code initialize} request arrives. */
    final CountDownLatch arrived = new CountDownLatch(1);

    /** Every {@code initialize} request waits for this before it is answered. */
    volatile CountDownLatch hold = new CountDownLatch(0);

    /** Time every {@code initialize} request takes. */
    volatile long initializeDelayMillis;

    /** Time every other request with an answer takes. */
    volatile long delayMillis;

    private final ExecutorService workers = new ThreadPoolExecutor(0, 64, 1, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "loopback-mcp");
                thread.setDaemon(true);
                return thread;
            });
    private final HttpServer server;
    private volatile OutputStream events;

    LoopbackMcpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/mcp", this::streamable);
        server.createContext("/sse", this::eventStream);
        server.createContext("/message", this::message);
        server.start();
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    McpServerSpec spec(String name) {
        return remote(name, McpServerSpec.STREAMABLE_HTTP, url("/mcp"), Map.of(), null);
    }

    static McpServerSpec remote(String name, String transport, String url, Map<String, String> headers,
            Duration timeout) {
        return new McpServerSpec(name, transport, null, null, null, url, headers, timeout);
    }

    /** @return number of MCP requests with this method */
    long count(String mcpMethod) {
        return requests.stream().filter(request -> request.endsWith(" " + mcpMethod)).count();
    }

    private void streamable(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = read(exchange);
            if ("initialize".equals(request.path("method").asText())) {
                arrived.countDown();
                await(hold);
            }
            if (failure != 0) {
                send(exchange, failure, "text/plain", "secret body");
            } else if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
            } else if (request.has("id")) {
                delay(request);
                send(exchange, 200, "application/json", answer(request));
            } else {
                exchange.sendResponseHeaders(202, -1);
            }
        }
    }

    private void eventStream(HttpExchange exchange) throws IOException {
        read(exchange);
        if (failure != 0) {
            send(exchange, failure, "text/plain", "secret body");
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        events = exchange.getResponseBody();
        emit("endpoint", "/message");
    }

    private void message(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = read(exchange);
            exchange.sendResponseHeaders(202, -1);
            if (request.has("id")) {
                delay(request);
                emit("message", answer(request));
            }
        }
    }

    private synchronized void emit(String event, String data) throws IOException {
        events.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        events.flush();
    }

    private JsonNode read(HttpExchange exchange) throws IOException {
        // The JDK server drops idle connections beyond 200 without notice, which a client reports as a failed request.
        exchange.getResponseHeaders().set("Connection", "close");
        byte[] body = exchange.getRequestBody().readAllBytes();
        JsonNode request = body.length == 0 ? JSON.createObjectNode() : JSON.readTree(body);
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                + exchange.getRequestHeaders().getFirst("Authorization") + " " + request.path("method").asText("-"));
        return request;
    }

    private static String answer(JsonNode request) throws IOException {
        Object result = switch (request.path("method").asText()) {
            case "initialize" -> Map.of("protocolVersion", request.path("params").path("protocolVersion").asText(),
                    "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "test", "version", "1"));
            case "tools/list" -> Map.of("tools", List.of(Map.of("name", "echo", "description", "Repeats the text",
                    "inputSchema", Map.of("type", "object", "properties", Map.of("text", Map.of("type", "string"))))));
            case "tools/call" -> Map.of("content", List.of(Map.of("type", "text", "text",
                    "echo:" + request.path("params").path("arguments").path("text").asText())));
            default -> Map.of();
        };
        return JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
    }

    private void delay(JsonNode request) throws IOException {
        try {
            TimeUnit.MILLISECONDS.sleep("initialize".equals(request.path("method").asText()) ? initializeDelayMillis
                    : delayMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
