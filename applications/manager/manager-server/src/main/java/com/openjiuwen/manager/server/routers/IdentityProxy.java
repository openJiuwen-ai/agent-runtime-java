/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.infrastructure.HttpRelay;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Set;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UrlPathHelper;

/**
 * Port of manager_server/routers/identity_proxy.py.
 *
 * <p>Management entry point for the Identity authentication and directory APIs: {@code /idp/v1/{path}} is
 * relayed to {@code MANAGER_WEB_IDP_TARGET + /v1/{path}} for the {@code auth}, {@code orgs} and {@code users}
 * trees only; any other first segment, or a {@code .}/{@code ..} segment, answers 404.
 *
 * @since 2026-12-18
 */
@RestController
public class IdentityProxy {
    /** Router prefix. */
    public static final String PREFIX = "/idp/v1";

    private static final Set<String> ALLOWED_ROOTS = Set.of("auth", "orgs", "users");

    private static final Set<String> DOT_SEGMENTS = Set.of(".", "..");

    private static final UrlPathHelper PATH_HELPER = new UrlPathHelper();

    private final Settings settings;

    private final HttpRelay httpRelay;

    /**
     * Creates the relay route.
     *
     * @param settings manager settings ({@code manager_web_idp_target})
     * @param httpRelay HTTP relay
     */
    public IdentityProxy(Settings settings, HttpRelay httpRelay) {
        this.settings = settings;
        this.httpRelay = httpRelay;
    }

    /**
     * Relays one identity request.
     *
     * @param request incoming request
     * @return the upstream response (or 502 {@code identity relay failed})
     * @throws HttpException 404 for paths outside the allowed trees
     */
    @RequestMapping(value = PREFIX + "/**", method = {RequestMethod.GET, RequestMethod.HEAD, RequestMethod.POST,
        RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.OPTIONS})
    public ResponseEntity<byte[]> relayIdentity(HttpServletRequest request) {
        String full = PATH_HELPER.getPathWithinApplication(request);
        String path = full.startsWith(PREFIX + "/") ? full.substring(PREFIX.length() + 1) : "";
        String[] parts = path.split("/", -1);
        if (!ALLOWED_ROOTS.contains(parts[0])) {
            throw new HttpException(404);
        }
        for (String part : parts) {
            if (DOT_SEGMENTS.contains(part)) {
                throw new HttpException(404);
            }
        }
        String base = stripTrailingSlashes(settings.managerWebIdpTarget());
        // Use the encoded path so identifiers and OIDC parameters survive the relay.
        String tail = HttpRelay.encodedTail(request, PREFIX + "/", path);
        return httpRelay.relay(request, base + "/v1/" + tail, "identity", HttpRelay.DEFAULT_TIMEOUT, false, base);
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}
