/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An OpenAI-compatible model on the loopback interface that records its requests.
 *
 * <p>It calls the tool the user text names, as {@code call <tool>}, when the request offers it, and ends the turn
 * otherwise.
 *
 * @since 2026-12-23
 */
final class LoopbackModel implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final HttpServer server;

    LoopbackModel() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
    }

    ModelDefinition definition() {
        return new ModelDefinition("openai", "test-only", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "test-model", true);
    }

    /** @return the requests since the last call */
    List<JsonNode> takeRequests() {
        List<JsonNode> taken = List.copyOf(requests);
        requests.clear();
        return taken;
    }

    /**
     * Lists the MCP tools of a request.
     *
     * @param request a recorded request
     * @return function names that start with {@code mcp_}
     */
    static List<String> mcpTools(JsonNode request) {
        return toolNames(request).stream().filter(name -> name.startsWith("mcp_")).toList();
    }

    private static List<String> toolNames(JsonNode request) {
        List<String> names = new ArrayList<>();
        request.path("tools").forEach(tool -> names.add(tool.path("function").path("name").asText()));
        return names;
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            requests.add(request);
            Map<String, Object> message = Map.of("role", "assistant", "content", "done");
            String finish = "stop";
            JsonNode last = request.path("messages").path(request.path("messages").size() - 1);
            for (String tool : toolNames(request)) {
                if ("user".equals(last.path("role").asText()) && last.toString().contains("call " + tool + " ")) {
                    message = Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of("index", 0,
                            "id", "call-1", "type", "function",
                            "function", Map.of("name", tool, "arguments", "{\"text\":\"hello\"}"))));
                    finish = "tool_calls";
                }
            }
            boolean isStream = request.path("stream").asBoolean();
            String envelope = JSON.writeValueAsString(Map.of("id", "test", "object",
                    isStream ? "chat.completion.chunk" : "chat.completion", "created", 1, "model", "test-model",
                    "choices", List.of(Map.of("index", 0, isStream ? "delta" : "message", message, "finish_reason",
                            finish))));
            exchange.getResponseHeaders().set("Content-Type", isStream ? "text/event-stream" : "application/json");
            byte[] body = (isStream ? "data: " + envelope + "\n\ndata: [DONE]\n\n" : envelope)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
