/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Tests for {@link CorsMiddleware} (port of the Starlette {@code CORSMiddleware} configuration of
 * identity_center/app.py). Expected headers were taken from Starlette 1.10 with {@code allow_origins=["*"]},
 * {@code allow_credentials=True}, {@code allow_methods=["*"]} and {@code allow_headers=["*"]}.
 *
 * @since 2026-12-18
 */
class CorsMiddlewareTest {
    @Test
    void preflight_anyOrigin_isAnsweredWithoutReachingTheRouter() throws Exception {
        // Given: a browser preflight for a DELETE with custom headers
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/v1/anything");
        request.addHeader("Origin", "http://a.com");
        request.addHeader("Access-Control-Request-Method", "DELETE");
        request.addHeader("Access-Control-Request-Headers", "X-Foo, Authorization");
        MockFilterChain chain = new MockFilterChain();

        // When
        MockHttpServletResponse response = run(request, chain);

        // Then
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("OK");
        assertThat(response.getContentType()).isEqualTo("text/plain; charset=utf-8");
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://a.com");
        assertThat(response.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
        assertThat(response.getHeader("Access-Control-Allow-Methods"))
                .isEqualTo("DELETE, GET, HEAD, OPTIONS, PATCH, POST, PUT, QUERY");
        assertThat(response.getHeader("Access-Control-Allow-Headers")).isEqualTo("X-Foo, Authorization");
        assertThat(response.getHeader("Access-Control-Max-Age")).isEqualTo("600");
        assertThat(response.getHeader("Vary")).isEqualTo("Origin, Access-Control-Request-Method, "
                + "Access-Control-Request-Headers, Access-Control-Request-Private-Network");
    }

    @Test
    void preflight_withoutRequestedHeaders_omitsAllowHeaders() throws Exception {
        // Given
        MockHttpServletRequest request = preflight("GET");

        // When
        MockHttpServletResponse response = run(request, new MockFilterChain());

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Access-Control-Allow-Headers")).isNull();
    }

    @Test
    void preflight_unknownMethod_is400DisallowedMethod() throws Exception {
        // Given: methods are compared case-sensitively against Starlette's list
        MockHttpServletRequest request = preflight("get");

        // When
        MockHttpServletResponse response = run(request, new MockFilterChain());

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("Disallowed CORS method");
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://a.com");
    }

    @Test
    void preflight_privateNetwork_is400() throws Exception {
        // Given: allow_private_network is False
        MockHttpServletRequest request = preflight("TRACE");
        request.addHeader("Access-Control-Request-Private-Network", "true");

        // When
        MockHttpServletResponse response = run(request, new MockFilterChain());

        // Then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("Disallowed CORS method, private-network");
    }

    @Test
    void optionsWithoutOrigin_isNotAPreflight() throws Exception {
        // Given: no Origin header
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/v1/x");
        request.addHeader("Access-Control-Request-Method", "GET");
        MockFilterChain chain = new MockFilterChain();

        // When
        MockHttpServletResponse response = run(request, chain);

        // Then: passed to the router; only Vary is added
        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getHeader("Vary")).isEqualTo("Origin");
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    void simpleRequest_withOrigin_echoesOriginWithCredentials() throws Exception {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/x");
        request.addHeader("Origin", "http://a.com");
        MockFilterChain chain = new MockFilterChain();

        // When
        MockHttpServletResponse response = run(request, chain);

        // Then
        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://a.com");
        assertThat(response.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
        assertThat(response.getHeader("Vary")).isEqualTo("Origin");
    }

    @Test
    void simpleRequest_withoutOrigin_onlyVaries() throws Exception {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/x");

        // When
        MockHttpServletResponse response = run(request, new MockFilterChain());

        // Then
        assertThat(response.getHeader("Vary")).isEqualTo("Origin");
        assertThat(response.getHeader("Access-Control-Allow-Credentials")).isNull();
    }

    private static MockHttpServletRequest preflight(String method) {
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/v1/x");
        request.addHeader("Origin", "http://a.com");
        request.addHeader("Access-Control-Request-Method", method);
        return request;
    }

    private static MockHttpServletResponse run(MockHttpServletRequest request, MockFilterChain chain)
            throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new CorsMiddleware().doFilter(request, response, chain);
        return response;
    }
}
