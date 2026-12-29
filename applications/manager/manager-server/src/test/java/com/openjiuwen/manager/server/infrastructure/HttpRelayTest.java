/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Tests of {@link HttpRelay} (manager_server/infrastructure/http_relay.py) against a local upstream: header
 * filtering, query and body pass-through, decoded bodies and the 502 fallback.
 *
 * @since 2026-12-18
 */
class HttpRelayTest {
    private HttpServer upstream;

    private final AtomicReference<HttpExchange> seen = new AtomicReference<>();

    private final AtomicReference<byte[]> seenBody = new AtomicReference<>();

    private final HttpRelay relay = new HttpRelay();

    @BeforeEach
    void start() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", exchange -> {
            seen.set(exchange);
            seenBody.set(exchange.getRequestBody().readAllBytes());
            ByteArrayOutputStream gzip = new ByteArrayOutputStream();
            try (GZIPOutputStream out = new GZIPOutputStream(gzip)) {
                out.write("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            }
            byte[] body = gzip.toByteArray();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            exchange.getResponseHeaders().add("X-Upstream", "1");
            exchange.getResponseHeaders().add("Location", "http://identity:8770/v1/x");
            exchange.sendResponseHeaders(201, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
    }

    @AfterEach
    void stop() {
        upstream.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    @Test
    void quote_values_matchUrllibQuoteWithSlashSafe() {
        // Given / When / Then
        assertThat(HttpRelay.quote("a b/c")).isEqualTo("a%20b/c");
        assertThat(HttpRelay.quote("x+y=z&~_.-")).isEqualTo("x%2By%3Dz%26~_.-");
        assertThat(HttpRelay.quote("中")).isEqualTo("%E4%B8%AD");
    }

    @Test
    void encodedTail_rawPathWithPrefix_keepsPercentEncoding() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/idp/v1/users/a%2Fb");

        // When / Then
        assertThat(HttpRelay.encodedTail(request, "/idp/v1/", "users/a/b")).isEqualTo("users/a%2Fb");
        assertThat(HttpRelay.encodedTail(new MockHttpServletRequest("GET", "/other"), "/idp/v1/", "users/a b"))
            .isEqualTo("users/a%20b");
    }

    @Test
    void relay_request_forwardsEndToEndHeadersQueryAndBody() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/x");
        request.setQueryString("a=1&b=%2F");
        request.setContent("payload".getBytes(StandardCharsets.UTF_8));
        request.addHeader("Connection", "keep-alive, X-Drop");
        request.addHeader("X-Drop", "1");
        request.addHeader("Keep-Alive", "5");
        request.addHeader("Host", "manager.example");
        request.addHeader("X-Jiuwen-Web-Surface", "user");
        request.addHeader("X-Keep", "yes");
        request.addHeader("Accept-Encoding", "gzip");

        // When
        ResponseEntity<byte[]> response = relay.relay(request, base() + "/up/path?ignored=1", "api");

        // Then
        HttpExchange exchange = seen.get();
        assertThat(exchange.getRequestMethod()).isEqualTo("PUT");
        assertThat(exchange.getRequestURI().getRawPath()).isEqualTo("/up/path");
        assertThat(exchange.getRequestURI().getRawQuery()).isEqualTo("a=1&b=%2F");
        assertThat(seenBody.get()).isEqualTo("payload".getBytes(StandardCharsets.UTF_8));
        assertThat(exchange.getRequestHeaders().getFirst("X-Keep")).isEqualTo("yes");
        assertThat(exchange.getRequestHeaders()).doesNotContainKeys("X-drop", "Keep-alive", "X-jiuwen-web-surface");
        assertThat(exchange.getRequestHeaders().getFirst("Host")).isNotEqualTo("manager.example");
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).isEqualTo("{\"ok\":true}");
        assertThat(response.getHeaders().containsHeader("content-encoding")).isFalse();
        assertThat(response.getHeaders().containsHeader("content-length")).isFalse();
        assertThat(response.getHeaders().getFirst("x-upstream")).isEqualTo("1");
        // No identity base: Location is passed through untouched.
        assertThat(response.getHeaders().getFirst("location")).isEqualTo("http://identity:8770/v1/x");
    }

    @Test
    void relay_noIncomingQuery_dropsUpstreamQuery() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/x");

        // When
        relay.relay(request, base() + "/up?ignored=1", "api");

        // Then
        assertThat(seen.get().getRequestURI().getRawQuery()).isNull();
    }

    @Test
    void relay_identityBase_addsSurfaceHeaderAndRewritesLocation() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/x");
        request.addHeader("X-Jiuwen-Web-Surface", "user");

        // When
        ResponseEntity<byte[]> response = relay.relay(request, base() + "/v1/x", "identity", 30.0, false,
            "http://identity:8770");

        // Then
        assertThat(seen.get().getRequestHeaders().get("X-jiuwen-web-surface")).isEqualTo(List.of("manager"));
        assertThat(response.getHeaders().getFirst("location")).isEqualTo("/idp/v1/x");
    }

    @Test
    void relay_upstreamDown_returns502WithTag() throws IOException {
        // Given: a port with nothing listening
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }

        // When
        ResponseEntity<byte[]> response = relay.relay(new MockHttpServletRequest("GET", "/x"),
            "http://127.0.0.1:" + port + "/v1", "identity");

        // Then
        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).isEqualTo("identity relay failed");
    }
}
