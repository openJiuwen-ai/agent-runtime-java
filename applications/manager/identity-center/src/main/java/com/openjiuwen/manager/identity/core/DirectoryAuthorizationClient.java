/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Port of identity_center/core/authorization.py ({@code DirectoryAuthorizationClient}).
 *
 * <p>Queries directory-management eligibility through the authorization service API
 * ({@code GET <MANAGER_WEB_PROXY_TARGET>/api/v1/authz/me}) and resolves the current management eligibility without
 * accessing the role database. Constructing the client performs no request. Like the Python client (httpx with
 * {@code trust_env=False}, {@code follow_redirects=False}, 3 s timeout) it ignores proxies, never follows
 * redirects and bounds each query by 3 seconds overall.
 *
 * @since 2026-12-18
 */
public class DirectoryAuthorizationClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final String AUTHZ_PATH = "/api/v1/authz/me";
    private static final int UNAUTHORIZED = 401;
    private static final int FORBIDDEN = 403;
    private static final int SUCCESS_MIN = 200;
    private static final int SUCCESS_MAX = 299;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String baseUrl;
    private final HttpClient http;

    /**
     * Creates the client with its own HTTP connection pool.
     *
     * @param managerBaseUrl base URL of the authorization service (blank means not configured)
     */
    public DirectoryAuthorizationClient(String managerBaseUrl) {
        this(managerBaseUrl, HttpClient.newBuilder()
                .connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build());
    }

    /**
     * Creates the client on a given HTTP client (Python {@code transport} parameter, used by tests).
     *
     * @param managerBaseUrl base URL of the authorization service (blank means not configured)
     * @param http HTTP client
     */
    public DirectoryAuthorizationClient(String managerBaseUrl, HttpClient http) {
        this.baseUrl = managerBaseUrl == null ? "" : managerBaseUrl.strip();
        this.http = http;
    }

    /**
     * Checks the supplied session's latest eligibility, bound to its subject.
     *
     * @param token caller's access token
     * @param userId subject the decision must belong to
     * @return whether the user may manage the directory (false when the service answers 403)
     * @throws AuthorizationSessionInvalidError when the service answers 401
     * @throws AuthorizationUnavailableError when not configured, on transport errors, timeouts, non-2xx answers,
     *     invalid bodies or a subject mismatch
     */
    public boolean isDirectoryAdmin(String token, String userId) {
        if (baseUrl.isEmpty()) {
            throw new AuthorizationUnavailableError("authorization endpoint is not configured");
        }
        AuthorizationResponse decision;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl).resolve(AUTHZ_PATH))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> response = send(request);
            if (response.statusCode() == UNAUTHORIZED) {
                throw new AuthorizationSessionInvalidError("login session rejected");
            }
            if (response.statusCode() == FORBIDDEN) {
                return false;
            }
            if (response.statusCode() < SUCCESS_MIN || response.statusCode() > SUCCESS_MAX) {
                throw new IOException("authorization service returned HTTP " + response.statusCode());
            }
            decision = AuthorizationResponse.modelValidate(JSON.readTree(response.body()));
        } catch (IOException | TimeoutException | IllegalArgumentException exc) {
            throw new AuthorizationUnavailableError("authorization query failed", exc);
        }
        if (!decision.data().userId().equals(userId)) {
            throw new AuthorizationUnavailableError("authorization subject mismatch");
        }
        return decision.data().isPlatformAdmin();
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, TimeoutException {
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException exc) {
            future.cancel(true);
            throw exc;
        } catch (InterruptedException exc) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("authorization query interrupted", exc);
        } catch (ExecutionException exc) {
            Throwable cause = exc.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof UncheckedIOException) {
                throw ((UncheckedIOException) cause).getCause();
            }
            throw new IOException("authorization query failed", cause);
        }
    }

    /**
     * Closes the HTTP connection pool owned by this application. The JDK 17 {@link HttpClient} has no close
     * operation; its idle connections are released when the client becomes unreachable.
     */
    public void close() {
        // Nothing to release explicitly on JDK 17 (HttpClient#close exists only from JDK 21).
    }
}
