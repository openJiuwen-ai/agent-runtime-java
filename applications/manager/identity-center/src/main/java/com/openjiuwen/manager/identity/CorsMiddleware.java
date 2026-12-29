/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Port of identity_center/app.py ({@code application.add_middleware(CORSMiddleware, allow_origins=["*"],
 * allow_credentials=True, allow_methods=["*"], allow_headers=["*"])}).
 *
 * <p>Reproduces Starlette's {@code CORSMiddleware} (Starlette 1.10, code repository
 * <a href="https://github.com/encode/starlette">encode/starlette</a>, unverified against other releases) for
 * exactly that configuration, in front of every route (including unknown paths):
 * <ul>
 *   <li>Preflight ({@code OPTIONS} with {@code Origin} and {@code Access-Control-Request-Method}): answered here
 *       without reaching the router. 200 {@code OK} (text/plain) with the requested origin echoed, credentials
 *       allowed, every Starlette method listed, the requested headers mirrored and {@code Max-Age: 600}; 400
 *       {@code Disallowed CORS method[, private-network]} for an unknown method or a private-network request.</li>
 *   <li>Every other request: {@code Vary: Origin}; with an {@code Origin} header also the echoed origin and
 *       {@code Access-Control-Allow-Credentials: true}.</li>
 * </ul>
 * Spring's own CORS processing is not configured, so these headers are the only CORS headers of the service.
 * Unhandled 500 errors do not carry them (Starlette's ServerErrorMiddleware sits outside the CORS middleware);
 * {@link ExceptionHandlers} resets the response for those.
 *
 * @since 2026-12-18
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorsMiddleware extends OncePerRequestFilter {
    /** Starlette {@code ALL_METHODS} (what {@code allow_methods=["*"]} expands to). */
    public static final List<String> ALL_METHODS =
            List.of("DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT", "QUERY");

    /** {@code max_age} default. */
    public static final int MAX_AGE = 600;

    private static final Set<String> ALLOWED_METHODS = Set.copyOf(ALL_METHODS);
    private static final String PREFLIGHT_VARY = "Origin, Access-Control-Request-Method, "
            + "Access-Control-Request-Headers, Access-Control-Request-Private-Network";
    private static final int OK = 200;
    private static final int BAD_REQUEST = 400;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        if (origin != null && "OPTIONS".equals(request.getMethod())
                && request.getHeader("Access-Control-Request-Method") != null) {
            preflightResponse(request, response, origin);
            return;
        }
        simpleResponseHeaders(response, origin);
        chain.doFilter(request, response);
    }

    /** Starlette {@code preflight_response}. */
    private static void preflightResponse(HttpServletRequest request, HttpServletResponse response, String origin)
            throws IOException {
        String requestedMethod = request.getHeader("Access-Control-Request-Method");
        String requestedHeaders = request.getHeader("Access-Control-Request-Headers");
        String requestedPrivateNetwork = request.getHeader("Access-Control-Request-Private-Network");

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Vary", PREFLIGHT_VARY);
        headers.put("Access-Control-Allow-Methods", String.join(", ", ALL_METHODS));
        headers.put("Access-Control-Max-Age", String.valueOf(MAX_AGE));
        headers.put("Access-Control-Allow-Credentials", "true");
        List<String> failures = new ArrayList<>();
        // Every origin is allowed; with credentials the origin is echoed instead of "*".
        headers.put("Access-Control-Allow-Origin", origin);
        if (!ALLOWED_METHODS.contains(requestedMethod)) {
            failures.add("method");
        }
        // All headers are allowed, so the requested headers are mirrored back.
        if (requestedHeaders != null) {
            headers.put("Access-Control-Allow-Headers", requestedHeaders);
        }
        if (requestedPrivateNetwork != null) {
            failures.add("private-network");
        }
        headers.forEach(response::setHeader);
        String text = failures.isEmpty() ? "OK" : "Disallowed CORS " + String.join(", ", failures);
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        response.setStatus(failures.isEmpty() ? OK : BAD_REQUEST);
        response.setContentType("text/plain; charset=utf-8");
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /** Starlette {@code send} wrapper of {@code simple_response}: headers of every non-preflight response. */
    private static void simpleResponseHeaders(HttpServletResponse response, String origin) {
        if (origin != null) {
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.setHeader("Access-Control-Allow-Credentials", "true");
        }
        response.addHeader("Vary", "Origin");
    }
}
