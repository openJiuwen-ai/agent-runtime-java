/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.concurrency.load;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Tests JSON-RPC response classification through the load client's HTTP entry points.
 */
class A2aConcurrentClientTest {
    private static final String SUCCESS = """
        {"jsonrpc":"2.0","id":"1","result":{"parts":[{"text":"error"}]}}""";

    private static final String FAILURE = """
        {"jsonrpc":"2.0","id":"1","error":{"code":-32603,"message":"failed"}}""";

    @Test
    void acceptsErrorTextInSuccessfulResult() throws IOException {
        assertThat(invoke(SUCCESS, false).payload()).isEqualTo(SUCCESS);
    }

    @Test
    void acceptsNestedErrorFieldInStreamingResult() throws IOException {
        String body = "event:jsonrpc\r\ndata:{\"jsonrpc\":\"2.0\",\r\ndata:\"result\":{\"error\":42}}\r\n\r\n";
        assertThat(invoke(body, true).isSuccess()).isTrue();
    }

    @Test
    void rejectsProtocolErrorEvenWhenStreamingRequestReturnsJson() throws IOException {
        assertThat(invoke(FAILURE, true).error()).contains(FAILURE);
    }

    @Test
    void rejectsErrorAfterSuccessfulEvent() throws IOException {
        String body = "data:{\"result\":{}}\n\ndata:" + FAILURE + "\n\n";
        assertThat(invoke(body, true).error()).contains(FAILURE);
    }

    @Test
    void rejectsNonStreamingError() throws IOException {
        assertThat(invoke(FAILURE, false).error()).isEqualTo(FAILURE);
    }

    @Test
    void acceptsSuccessfulEventsWithDoneMarker() throws IOException {
        String body = "data:" + SUCCESS + "\n\ndata: [DONE]\n\n";
        assertThat(invoke(body, true).payload()).startsWith(body);
    }

    private static A2aConcurrentClient.A2aResult invoke(String body, boolean stream) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            A2aConcurrentClient client = new A2aConcurrentClient(url, Duration.ofSeconds(5));
            return stream ? client.sendStreamingMessage("context", "hello") : client.sendMessage("context", "hello");
        } finally {
            server.stop(0);
        }
    }
}
