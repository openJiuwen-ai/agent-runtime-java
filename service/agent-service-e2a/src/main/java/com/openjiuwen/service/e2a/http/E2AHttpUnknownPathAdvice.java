/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

/**
 * Answers a path under the gateway prefix that phase one does not map.
 *
 * <p>The exception is raised by the static resource handler after no controller was selected, so it never
 * reaches an {@code ExceptionHandler} inside a controller: those are looked up only once a controller method
 * has been chosen. It has to be caught here instead.
 *
 * <p>The advice is registered without a scope, because the handler that raised the exception is not a
 * controller and a scope could never match it. So the path is checked here: a path outside the gateway
 * prefix is left to the framework, which answers it as it did before this advice existed.
 *
 * @since 2026-12-19
 */
@RestControllerAdvice
public class E2AHttpUnknownPathAdvice {
    /**
     * Create the advice.
     */
    public E2AHttpUnknownPathAdvice() {
    }

    /**
     * Answer an unmapped path under the gateway prefix with the gateway's failure shape. Status 404. The
     * gateway turns it into a failure, which has the same effect as {@code METHOD_NOT_FOUND} over WebSocket.
     *
     * <p>The path is read from the request, not from the exception: the static resource handler raises the
     * exception with an empty resource path, so {@code getResourcePath()} would answer {@code null}.
     *
     * @param request the request, for its path and correlation id
     * @param missing the framework's error
     * @return the failure body
     * @throws NoResourceFoundException when the path is outside the gateway prefix
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> unknownPath(HttpServletRequest request, NoResourceFoundException missing)
            throws NoResourceFoundException {
        if (!underGatewayPrefix(request)) {
            throw missing;
        }
        String requestId = request.getHeader("X-Request-Id");
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(HttpFrames.failure(E2AResponse.error(requestId,
                E2AConstants.CODE_METHOD_NOT_FOUND, "path not found: " + request.getRequestURI(), null)));
    }

    private static boolean underGatewayPrefix(HttpServletRequest request) {
        String path = request.getRequestURI();
        String prefix = E2AHttpController.PREFIX;
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }
}
