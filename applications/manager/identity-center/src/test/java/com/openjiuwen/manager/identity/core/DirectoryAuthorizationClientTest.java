/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.openjiuwen.manager.identity.infrastructure.Settings;

/**
 * Tests for {@link DirectoryAuthorizationClient} (port of
 * identity_center/tests/unit_tests/test_directory_authorization.py: authorization API decisions must be current,
 * explicit and bound to the caller). The httpx {@code MockTransport} becomes an in-memory {@link HttpClient}.
 *
 * @since 2026-12-18
 */
class DirectoryAuthorizationClientTest {
    private static final String BASE = "https://authorization.test";

    @Test
    void isDirectoryAdmin_sameSubjectTwice_queriesOnEveryRequest() {
        // Given: an authorization service whose decision changes between two calls
        boolean[] allowed = {true};
        FakeClient http = new FakeClient(request -> FakeClient.reply(200,
                "{\"code\":200,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":" + allowed[0] + "}}"));
        DirectoryAuthorizationClient client = new DirectoryAuthorizationClient(BASE, http);

        // When: the same session is checked twice
        boolean first = client.isDirectoryAdmin("session-A", "A");
        allowed[0] = false;
        boolean second = client.isDirectoryAdmin("session-A", "A");
        client.close();

        // Then: both answers are current and each call queried the endpoint with the caller's bearer token
        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(http.requests).hasSize(2);
        assertThat(http.requests).allSatisfy(request -> {
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer session-A");
            assertThat(request.uri().toString()).isEqualTo(BASE + "/api/v1/authz/me");
            assertThat(request.method()).isEqualTo("GET");
        });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "http://manager-a:8876|http://manager-a:8876/api/v1/authz/me",
        "http://manager-a:8876/|http://manager-a:8876/api/v1/authz/me",
        "' http://manager-a:8876/ '|http://manager-a:8876/api/v1/authz/me",
        "http://[::1]:8765/|http://[::1]:8765/api/v1/authz/me",
    })
    void isDirectoryAdmin_managerProxyTarget_configuresAuthorizationUrl(String target, String expected) {
        // Given: MANAGER_WEB_PROXY_TARGET set to the manager address
        Settings settings = Settings.of(Map.of("MANAGER_WEB_PROXY_TARGET", target));
        FakeClient http = new FakeClient(request -> FakeClient.reply(200,
                "{\"code\":200,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":true}}"));
        DirectoryAuthorizationClient client = new DirectoryAuthorizationClient(settings.managerBaseUrl(), http);

        // When
        boolean allowed = client.isDirectoryAdmin("session-A", "A");

        // Then: the authorization path is resolved against the host root
        assertThat(allowed).isTrue();
        assertThat(http.requests).hasSize(1);
        assertThat(http.requests.get(0).uri().toString()).isEqualTo(expected);
        assertThat(http.requests.get(0).headers().firstValue("Authorization")).contains("Bearer session-A");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"code\":200,\"data\":{\"user_id\":\"B\",\"is_platform_admin\":true}}",
        "{\"code\":200,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":\"true\"}}",
        "{\"code\":200,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":1}}",
        "{\"code\":200,\"data\":{\"user_id\":\"A\",\"manager_access\":true}}",
        "{\"code\":500,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":true}}",
        "{\"data\":{\"user_id\":\"A\",\"is_platform_admin\":true}}",
        "{\"code\":\"200\",\"data\":{\"user_id\":\"A\",\"is_platform_admin\":true}}",
        "{\"code\":true,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":true}}",
        "{\"code\":200,\"data\":{\"user_id\":1,\"is_platform_admin\":true}}",
        "{\"code\":200,\"data\":null}",
        "[200]",
        "not json",
        "",
    })
    void isDirectoryAdmin_invalidOrMismatchedDecision_isUnavailable(String body) {
        // Given: an answer that is not a valid decision for subject A
        DirectoryAuthorizationClient client =
                new DirectoryAuthorizationClient(BASE, new FakeClient(request -> FakeClient.reply(200, body)));

        // When / Then
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationUnavailableError.class);
    }

    @Test
    void isDirectoryAdmin_codeAsFloat200_isAccepted() {
        // Given: pydantic Literal[200] accepts the JSON number 200.0 (equal to 200)
        DirectoryAuthorizationClient client = new DirectoryAuthorizationClient(BASE, new FakeClient(request ->
                FakeClient.reply(200, "{\"code\":200.0,\"data\":{\"user_id\":\"A\",\"is_platform_admin\":true},"
                        + "\"extra\":1}")));

        // When / Then
        assertThat(client.isDirectoryAdmin("session-A", "A")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 500, 503, 404, 204})
    void isDirectoryAdmin_failedService_doesNotAllowAccess(int status) {
        // Given: a redirect or an error answer
        DirectoryAuthorizationClient client =
                new DirectoryAuthorizationClient(BASE, new FakeClient(request -> FakeClient.reply(status, "")));

        // When / Then
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationUnavailableError.class);
    }

    @Test
    void isDirectoryAdmin_transportTimeout_isUnavailable() {
        // Given: the transport times out (httpx.ReadTimeout)
        DirectoryAuthorizationClient client = new DirectoryAuthorizationClient(BASE, new FakeClient(request ->
                CompletableFuture.failedFuture(new HttpTimeoutException("authorization timeout"))));

        // When / Then
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationUnavailableError.class)
                .hasMessage("authorization query failed");
    }

    @Test
    void isDirectoryAdmin_noAnswerWithinThreeSeconds_isUnavailable() {
        // Given: a transport that never answers (asyncio.timeout(3.0) in Python)
        DirectoryAuthorizationClient client =
                new DirectoryAuthorizationClient(BASE, new FakeClient(request -> new CompletableFuture<>()));
        long start = System.nanoTime();

        // When / Then: the overall query deadline is three seconds
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationUnavailableError.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(2900),
                Duration.ofSeconds(10));
    }

    @Test
    void isDirectoryAdmin_401_rejectsTheSession() {
        // Given: the authorization service rejects the login session
        DirectoryAuthorizationClient client =
                new DirectoryAuthorizationClient(BASE, new FakeClient(request -> FakeClient.reply(401, "")));

        // When / Then
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationSessionInvalidError.class);
    }

    @Test
    void isDirectoryAdmin_403_deniesPermission() {
        // Given: the authorization service denies the permission
        DirectoryAuthorizationClient client =
                new DirectoryAuthorizationClient(BASE, new FakeClient(request -> FakeClient.reply(403, "")));

        // When / Then
        assertThat(client.isDirectoryAdmin("session-A", "A")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void isDirectoryAdmin_missingEndpoint_makesNoOutboundRequest(String target) {
        // Given: no authorization endpoint configured
        FakeClient http = new FakeClient(request -> {
            throw new AssertionError("missing endpoint must not make an outbound request");
        });
        DirectoryAuthorizationClient client = new DirectoryAuthorizationClient(target, http);

        // When / Then
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationUnavailableError.class)
                .hasMessage("authorization endpoint is not configured");
        assertThat(http.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://[invalid", "http://manager-a:invalid"})
    void isDirectoryAdmin_invalidTarget_isUnavailableWithoutRequest(String target) {
        // Given: an invalid target; creating the client must still succeed
        FakeClient http = new FakeClient(request -> {
            throw new AssertionError("invalid target must not make an outbound request");
        });
        DirectoryAuthorizationClient client = new DirectoryAuthorizationClient(target, http);

        // When / Then
        assertThatThrownBy(() -> client.isDirectoryAdmin("session-A", "A"))
                .isInstanceOf(AuthorizationUnavailableError.class);
        assertThat(http.requests).isEmpty();
    }

    /** In-memory {@link HttpClient} (httpx {@code MockTransport}); answers every request with a String body. */
    private static final class FakeClient extends HttpClient {
        private final List<HttpRequest> requests = new ArrayList<>();
        private final Function<HttpRequest, CompletableFuture<HttpResponse<String>>> handler;

        FakeClient(Function<HttpRequest, CompletableFuture<HttpResponse<String>>> handler) {
            this.handler = handler;
        }

        static CompletableFuture<HttpResponse<String>> reply(int status, String body) {
            return CompletableFuture.completedFuture(new StringResponse(status, body));
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
                throws IOException {
            throw new IOException("synchronous send is not used by the client");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler) {
            requests.add(request);
            return (CompletableFuture<HttpResponse<T>>) (CompletableFuture<?>) handler.apply(request);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler, HttpResponse.PushPromiseHandler<T> push) {
            return sendAsync(request, responseBodyHandler);
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException("no TLS in the fake client");
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    /** Minimal response with a String body. */
    private record StringResponse(int statusCode, String body) implements HttpResponse<String> {
        @Override
        public HttpRequest request() {
            return HttpRequest.newBuilder(URI.create(BASE)).build();
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (name, value) -> true);
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return URI.create(BASE);
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
