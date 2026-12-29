/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.infrastructure.HttpRelay;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Port of manager_server/tests/unit_tests/test_manager_identity_proxy.py: the {@code /idp/v1} relay keeps the
 * encoded path and query, the request body and headers, adds the manager surface marker, preserves repeated
 * {@code Set-Cookie} headers and rewrites identity-internal redirects to {@code /idp}.
 *
 * @since 2026-12-18
 */
class IdentityProxyTest {
    private static final String PATH = "v1/auth/federation/example/callback?state=a%2Bb&code=x%2Fy";

    private HttpServer identity;

    private final AtomicReference<String> failure = new AtomicReference<>();

    private final AtomicInteger status = new AtomicInteger(200);

    private final AtomicReference<String> location = new AtomicReference<>();

    private final AtomicInteger hits = new AtomicInteger();

    private MockMvc mvc;

    @BeforeEach
    void start() throws IOException {
        identity = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        identity.createContext("/", this::handle);
        identity.start();
        String base = "http://127.0.0.1:" + identity.getAddress().getPort();
        Settings settings = Settings.of(Map.of("MANAGER_WEB_IDP_TARGET", base + "/"));
        mvc = MockMvcBuilders.standaloneSetup(new IdentityProxy(settings, new HttpRelay()))
            .setControllerAdvice(new AppErrorModule())
            .build();
    }

    @AfterEach
    void stop() {
        identity.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + identity.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        hits.incrementAndGet();
        String uri = exchange.getRequestURI().getRawPath() + "?" + exchange.getRequestURI().getRawQuery();
        byte[] body = exchange.getRequestBody().readAllBytes();
        String problem = null;
        if (!("/" + PATH).equals(uri)) {
            problem = "url " + uri;
        } else if (!"POST".equals(exchange.getRequestMethod())) {
            problem = "method " + exchange.getRequestMethod();
        } else if (!"manager".equals(exchange.getRequestHeaders().getFirst("x-jiuwen-web-surface"))) {
            problem = "surface header";
        } else if (!"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("authorization"))) {
            problem = "authorization";
        } else if (!"state=example".equals(exchange.getRequestHeaders().getFirst("cookie"))) {
            problem = "cookie";
        } else if (!"code=a%2Bb".equals(new String(body, StandardCharsets.UTF_8))) {
            problem = "body";
        }
        failure.set(problem);
        exchange.getResponseHeaders().add("Set-Cookie", "one=a; Path=/idp");
        exchange.getResponseHeaders().add("Set-Cookie", "two=b; HttpOnly");
        if (location.get() != null) {
            exchange.getResponseHeaders().add("Location", location.get().replace("{base}", base()));
        }
        exchange.sendResponseHeaders(status.get(), -1);
        exchange.close();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NONE", value = {
        "200, NONE, NONE",
        "303, https://login.example.org/authorize, https://login.example.org/authorize",
        "307, {base}/v1/users/, /idp/v1/users/",
        "307, {base}/v1/auth/?next=a%2Fb&origin={base}#state, /idp/v1/auth/?next=a%2Fb&origin={base}#state",
        "401, NONE, NONE",
    })
    void relayIdentity_request_relayedAndResponsePreserved(int code, String upstreamLocation, String expected)
        throws Exception {
        // Given
        status.set(code);
        location.set(upstreamLocation);

        // When
        MockHttpServletResponse response = mvc.perform(post(new URI("http://manager/idp/" + PATH))
                .content("code=a%2Bb".getBytes(StandardCharsets.UTF_8))
                .header("Authorization", "Bearer test-token")
                .header("Cookie", "state=example")
                .header("Content-Type", "application/x-www-form-urlencoded"))
            .andReturn().getResponse();

        // Then
        assertThat(failure.get()).isNull();
        assertThat(response.getStatus()).isEqualTo(code);
        assertThat(response.getHeaders("Set-Cookie")).containsExactly("one=a; Path=/idp", "two=b; HttpOnly");
        String want = expected == null ? null : expected.replace("{base}", base());
        assertThat(response.getHeader("Location")).isEqualTo(want);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/idp/v1/admin/x", "/idp/v1/", "/idp/v1", "/idp/v1/auth/../admin", "/idp/v1/users/./x"})
    void relayIdentity_pathOutsideAllowedTrees_notFound(String path) throws Exception {
        // Given / When / Then
        mvc.perform(get(new URI("http://manager" + path)))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\":\"Not Found\"}"));
        assertThat(hits.get()).isZero();
    }

    @Test
    void relayIdentity_upstreamDown_returns502() throws Exception {
        // Given
        identity.stop(0);

        // When / Then
        mvc.perform(get(new URI("http://manager/idp/v1/orgs")))
            .andExpect(status().isBadGateway())
            .andExpect(content().string("identity relay failed"));
        assertThat(List.of(hits.get())).containsExactly(0);
    }
}
