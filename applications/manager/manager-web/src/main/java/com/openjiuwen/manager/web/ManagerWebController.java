/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import com.openjiuwen.manager.web.infrastructure.HttpRelay;
import com.openjiuwen.manager.web.infrastructure.RelayOptions;
import com.openjiuwen.manager.web.infrastructure.RelayResponse;
import com.openjiuwen.manager.web.infrastructure.UrlQuoting;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of {@code create_manager_web_app(...)} in manager_server/manager_web.py: the routes of
 * the Manager Web server, evaluated in the same order as the FastAPI routes.
 *
 * <ol>
 *   <li>{@code /api/{tail:path}} (all methods): relay to Manager Server {@code /api}, following
 *       redirects; {@code v1/user-console} is not served on the management origin.</li>
 *   <li>{@code /idp/{tail:path}} (all methods): relay to Manager Server {@code /idp} keeping the
 *       raw encoded path; successful identity deletions schedule the team-reclaim cascade.</li>
 *   <li>{@code /{prefix}/{tail:path}} for POST/PUT/PATCH/DELETE/OPTIONS: 404.</li>
 *   <li>{@code GET /{full_path:path}}: static files from the dist root, with SPA history
 *       fallback to index.html.</li>
 * </ol>
 *
 * <p>A single catch-all mapping dispatches manually so that the FastAPI route order and its
 * 404/405 answers are reproduced exactly.
 *
 * @since 2026-12-18
 */
@RestController
public class ManagerWebController {
    private static final Logger LOG = LoggerFactory.getLogger(ManagerWebController.class);

    private static final Set<String> UNKNOWN_WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    private static final String UNKNOWN_WRITE_ALLOW = "POST, PUT, PATCH, DELETE, OPTIONS";

    /** User-face prefixes that the management origin must not serve (they belong to User Web). */
    private static final Set<String> USER_FACE_PREFIXES =
            Set.of("chat", "gateway-api", "file-api", "share-api", "ws", "manager-api");

    private static final String HTML_UTF8 = "text/html; charset=utf-8";

    private static final byte[] METHOD_NOT_ALLOWED_BODY =
            "{\"detail\":\"Method Not Allowed\"}".getBytes(StandardCharsets.UTF_8);

    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);

    private final DistRoot distRoot;

    private final String backendUrl;

    private final boolean isWorkspaceQuotaEnabled;

    private final HttpRelay relay;

    private final ManagerWeb managerWeb;

    /**
     * Creates the routes and logs the startup lines of {@code main()}.
     *
     * @param settings resolved settings
     * @param distRoot location of the built UI
     * @param relay HTTP relay
     * @param managerWeb reclaim cascade helper
     * @throws IllegalStateException when the proxy target is not an http/https URL
     */
    public ManagerWebController(ManagerWebSettings settings, DistRoot distRoot, HttpRelay relay,
            ManagerWeb managerWeb) {
        try {
            this.backendUrl = ManagerWeb.coerceBackendUrl(settings.proxyTarget());
        } catch (IllegalArgumentException exc) {
            throw new IllegalStateException(exc.getMessage(), exc);
        }
        this.distRoot = distRoot;
        this.isWorkspaceQuotaEnabled = settings.isWorkspaceQuotaEnabled();
        this.relay = relay;
        this.managerWeb = managerWeb;
        if (settings.idpTarget().isPresent()) {
            LOG.warn("Configure MANAGER_WEB_IDP_TARGET on Manager Server to select the Identity upstream.");
        }
        LOG.info("serving {}", distRoot.describe());
        LOG.info("http://{}:{}", settings.host(), settings.port());
        LOG.info("/api relay -> {}", backendUrl);
        LOG.info("/idp relay -> {}/idp", backendUrl);
    }

    /**
     * Single entry point for every request; dispatches in FastAPI route order.
     *
     * @param request inbound request
     * @param response outbound response
     * @throws IOException when reading the request or writing the response fails
     */
    @RequestMapping(path = "/**", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
        RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.OPTIONS, RequestMethod.HEAD})
    public void route(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String rawPath = HttpRelay.rawPath(request);
        String path = UrlQuoting.unquote(rawPath);
        String method = request.getMethod();
        if (path.startsWith("/api/")) {
            relayManagerApi(request, response, path, path.substring("/api/".length()));
            return;
        }
        if (path.startsWith("/idp/")) {
            relayIdpApi(request, response, path, path.substring("/idp/".length()));
            return;
        }
        boolean isPrefixTailPath = isPrefixTailPath(path);
        if (isPrefixTailPath && UNKNOWN_WRITE_METHODS.contains(method)) {
            writeEmpty(response, path, HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if ("GET".equals(method)) {
            spaFallback(response, path, path.substring(1));
            return;
        }
        // FastAPI answers a path match with a wrong method with 405 from the first partial route.
        methodNotAllowed(response, path, isPrefixTailPath ? UNKNOWN_WRITE_ALLOW : "GET");
    }

    /**
     * Top-level boundary mirroring Starlette's ServerErrorMiddleware: any unhandled failure is a
     * plain-text 500 (e.g. a missing index.html, which Python reports the same way).
     *
     * @param exc unhandled failure
     * @param response outbound response
     * @throws IOException when writing the response fails
     */
    @ExceptionHandler(Exception.class)
    public void handleUnexpected(Exception exc, HttpServletResponse response) throws IOException {
        LOG.error("Unhandled exception while serving request", exc);
        if (response.isCommitted()) {
            return;
        }
        response.reset();
        response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        response.setContentType("text/plain; charset=utf-8");
        byte[] body = "Internal Server Error".getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /**
     * Port of {@code relay_manager_api}: platform management API goes to the local Manager API.
     * Some Manager Server collection routes end with a slash and FastAPI answers the slash-less
     * form with a 307 pointing at the cluster-internal host name; the proxy follows that
     * normalising redirect itself so the internal address never reaches the browser (which would
     * fail with "Failed to fetch").
     */
    private void relayManagerApi(HttpServletRequest request, HttpServletResponse response, String path,
            String tail) throws IOException {
        if (tail.equals("v1/user-console") || tail.startsWith("v1/user-console/")) {
            writeEmpty(response, path, HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        RelayResponse upstream = relay.relay(request, backendUrl + "/api/" + UrlQuoting.quoteHttpxPath(tail), "api",
                RelayOptions.defaults().withFollowRedirects(true));
        writeRelayed(response, path, upstream);
    }

    /**
     * Port of {@code relay_idp_api}: identity calls go through Manager Server, keeping the raw
     * encoded path; a successful organisation/user deletion or user-organisation update schedules
     * the reclaim cascade in the background before the response is returned.
     */
    private void relayIdpApi(HttpServletRequest request, HttpServletResponse response, String path, String tail)
            throws IOException {
        String upstreamPath = HttpRelay.encodedTail(request, "/idp/", tail);
        RelayResponse upstream = relay.relay(request, backendUrl + "/idp/" + upstreamPath, "manager",
                RelayOptions.defaults());
        if (upstream.isSuccess()) {
            Optional<String> authorization = Optional.ofNullable(request.getHeader("authorization"));
            ManagerWeb.matchCascade(request.getMethod(), tail)
                    .ifPresent(target -> managerWeb.spawnReclaim(target, backendUrl, authorization));
        }
        writeRelayed(response, path, upstream);
    }

    /**
     * Port of {@code spa_fallback}: existing static files are sent directly; every other path
     * (deep-link refreshes of /auth, /manager/*, /user/* ...) falls back to index.html for the
     * client-side router (production uses nginx try_files; this covers the built bundle).
     */
    private void spaFallback(HttpServletResponse response, String path, String fullPath) throws IOException {
        int slash = fullPath.indexOf('/');
        String first = slash < 0 ? fullPath : fullPath.substring(0, slash);
        if (USER_FACE_PREFIXES.contains(first)) {
            writeEmpty(response, path, HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        Optional<Resource> candidate = distRoot.find(fullPath);
        if (candidate.isPresent()) {
            Resource file = candidate.get();
            if ("index.html".equals(file.getFilename())) {
                writeIndex(response, path, file);
            } else {
                writeFile(response, path, file);
            }
            return;
        }
        writeIndex(response, path, distRoot.index());
    }

    /**
     * Port of {@code _index_html_response}: index.html with runtime config injected and no-cache
     * headers (the middleware then normalises Cache-Control for text/html).
     */
    private void writeIndex(HttpServletResponse response, String path, Resource index) throws IOException {
        String document;
        try (InputStream in = index.getInputStream()) {
            document = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        byte[] body = ManagerWeb.injectManagerWebRuntimeConfig(document, isWorkspaceQuotaEnabled)
                .getBytes(StandardCharsets.UTF_8);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setHeader("Cache-Control", ManagerWeb.INDEX_CACHE_CONTROL);
        response.setContentType(HTML_UTF8);
        response.setContentLength(body.length);
        applyCacheControl(response, path);
        response.getOutputStream().write(body);
    }

    /** Starlette {@code FileResponse}: guessed media type, length, Last-Modified and ETag. */
    private void writeFile(HttpServletResponse response, String path, Resource file) throws IOException {
        long length = file.contentLength();
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(guessContentType(file.getFilename()));
        response.setContentLengthLong(length);
        long lastModified = file.lastModified();
        response.setHeader("Last-Modified", HTTP_DATE.format(Instant.ofEpochMilli(lastModified)));
        response.setHeader("ETag", "\"" + Long.toHexString(lastModified) + "-" + Long.toHexString(length) + "\"");
        applyCacheControl(response, path);
        try (InputStream in = file.getInputStream(); OutputStream out = response.getOutputStream()) {
            in.transferTo(out);
        }
    }

    private void writeRelayed(HttpServletResponse response, String path, RelayResponse upstream) throws IOException {
        response.setStatus(upstream.statusCode());
        for (Map.Entry<String, String> header : upstream.headers()) {
            response.addHeader(header.getKey(), header.getValue());
        }
        response.setContentLength(upstream.body().length);
        applyCacheControl(response, path);
        response.getOutputStream().write(upstream.body());
    }

    private void writeEmpty(HttpServletResponse response, String path, int status) {
        response.setStatus(status);
        response.setContentLength(0);
        applyCacheControl(response, path);
    }

    private void methodNotAllowed(HttpServletResponse response, String path, String allow) throws IOException {
        response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
        response.setHeader("Allow", allow);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setContentLength(METHOD_NOT_ALLOWED_BODY.length);
        applyCacheControl(response, path);
        response.getOutputStream().write(METHOD_NOT_ALLOWED_BODY);
    }

    /** Applies the {@code static_cache_control} middleware before the body is written. */
    private static void applyCacheControl(HttpServletResponse response, String path) {
        ManagerWeb.cacheControlFor(path, Optional.ofNullable(response.getContentType()),
                Optional.ofNullable(response.getHeader("Cache-Control")))
                .ifPresent(value -> response.setHeader("Cache-Control", value));
    }

    /** {@code /{prefix}/{tail:path}}: a non-empty first segment followed by a slash. */
    private static boolean isPrefixTailPath(String path) {
        int slash = path.indexOf('/', 1);
        return slash > 1;
    }

    /** Starlette: {@code mimetypes.guess_type(path)[0] or "text/plain"}, charset added for text types. */
    static String guessContentType(String filename) {
        String type = Optional.ofNullable(filename).flatMap(MediaTypeFactory::getMediaType)
                .map(MediaType::toString).orElse("text/plain");
        if (type.startsWith("text/") && !type.contains("charset=")) {
            return type + "; charset=utf-8";
        }
        return type;
    }
}
