/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.userconsole.UserFaceUpstream;
import com.openjiuwen.manager.server.schemas.ResponseModel;

import jakarta.servlet.http.HttpServletResponse;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of manager_server/routers/user_console_routers.py ({@code public_user_console_router}).
 *
 * <p>Logout cleanup must also work with expired tokens; only this cookie-only endpoint is mounted outside the
 * authenticated business subtree (register.py mounts it at {@code /api/v1/user-console} without guards).
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/user-console")
public class PublicUserConsoleRouters {
    /**
     * Clears the user-plane dynamic proxy Cookie (called on logout, user switch, or before entering /chat without
     * a context).
     *
     * <p>No login required: on logout the token may already be invalid, but the HttpOnly cluster Cookie must
     * still be cleared, otherwise the next user is rejected (403) by {@code user-face-upstream} based on the old
     * instance.
     *
     * @param response servlet response
     * @return {@code {"cleared": true}}
     */
    @DeleteMapping("/active-cluster")
    public ResponseModel<Object> clearActiveCluster(HttpServletResponse response) {
        // Starlette delete_cookie: empty value, Max-Age=0 and an expiry in the past.
        ResponseCookie cookie = ResponseCookie.from(UserFaceUpstream.CLUSTER_ID_COOKIE, "")
                .path("/")
                .httpOnly(true)
                .sameSite("lax")
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cleared", true);
        return new ResponseModel<>(200, "success", data);
    }
}
