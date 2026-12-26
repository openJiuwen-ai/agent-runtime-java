/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

/**
 * Port of identity_center/app.py (FastAPI reads the whole request body before validating it, so validation errors
 * can quote it as {@code input}).
 *
 * <p>Spring MVC consumes the first byte of a body to test whether it is empty before it rejects an unsupported
 * content type; this filter caches what has been read so {@link ExceptionHandlers} can quote the complete raw
 * body of a non-JSON request ({@code model_attributes_type}), as FastAPI does.
 *
 * @since 2026-12-18
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RawBodyFilter extends OncePerRequestFilter {
    /** Largest body prefix kept in memory for error reports. */
    public static final int CACHE_LIMIT = 1024 * 1024;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        HttpServletRequest wrapped = request instanceof ContentCachingRequestWrapper
                ? request : new ContentCachingRequestWrapper(request, CACHE_LIMIT);
        chain.doFilter(wrapped, response);
    }
}
