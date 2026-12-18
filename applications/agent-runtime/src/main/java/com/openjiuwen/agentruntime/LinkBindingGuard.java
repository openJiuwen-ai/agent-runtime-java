/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Port of agent_runtime/main.py (create_app HTTP middleware {@code _link_binding_guard}).
 *
 * <p>Authorizes every inbound request against the link mTLS binding (a no-op unless enforced). A rejected
 * request gets HTTP 403 with {@code {"ok": false, "error_code": "LINK_BINDING_MISMATCH", "error_message": ...}}
 * and never reaches a handler. Runs first in the servlet filter chain.
 *
 * @since 2026-12-18
 */
public class LinkBindingGuard extends OncePerRequestFilter implements Ordered {
    /** Error code of a rejected link binding. */
    public static final String LINK_BINDING_MISMATCH = "LINK_BINDING_MISMATCH";

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LinkMTLSConfig linkMtls;

    /**
     * Creates the guard.
     *
     * @param linkMtls link mTLS configuration
     */
    public LinkBindingGuard(LinkMTLSConfig linkMtls) {
        this.linkMtls = Objects.requireNonNull(linkMtls, "linkMtls");
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        try {
            linkMtls.authorizeRequest(request);
        } catch (LinkProfileError exc) {
            LOG.warn("link binding rejected: {}", exc.getMessage());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("error_code", LINK_BINDING_MISMATCH);
            body.put("error_message", exc.getMessage());
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(JSON.writeValueAsString(body));
            return;
        }
        chain.doFilter(request, response);
    }
}
