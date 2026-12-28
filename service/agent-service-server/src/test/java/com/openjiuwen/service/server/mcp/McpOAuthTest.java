/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Runs the whole login against a small authorization server on this machine.
 *
 * @since 2026-12-28
 */
class McpOAuthTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CALLBACK = "http://127.0.0.1:5173";
    private static final String TENANT = "0123456789abcdef0123456789abcdef";

    @TempDir
    Path data;

    private final MovingClock clock = new MovingClock();
    private final Map<String, Reply> replies = new LinkedHashMap<>();
    private final List<Seen> requests = new CopyOnWriteArrayList<>();

    /** More than one: a test logs out while the server handles another request. */
    private final ExecutorService serverThreads = pool(4);
    private HttpServer server;
    private String origin;
    private ExtensionPaths personal;
    private McpOAuth oauth;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/", this::answer);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        personal = ExtensionPaths.personal(data);
        oauth = newOAuth();

        reply("/mcp", 401, "{}").challenge = "Bearer error=\"a, b\", resource_metadata=\"" + origin + "/resource\"";
        reply("/resource", 200, json(Map.of("resource", origin + "/mcp", "authorization_servers",
                List.of(origin + "/as/"))));
        reply("/.well-known/oauth-authorization-server/as", 200, serverMetadata());
        reply("/register", 201, json(Map.of("client_id", "client-1")));
        reply("/token", 200, json(Map.of("access_token", "access-1", "refresh_token", "refresh-1", "expires_in", 3600,
                "token_type", "Bearer")));
        reply("/revoke", 200, "{}");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        serverThreads.shutdownNow();
    }

    @Test
    void start_declaredPackage_answersLoginPageWithPkceAndResource() throws Exception {
        Map<String, Object> result = start(personal, "demo");

        assertThat(result).containsEntry("type", "auth_required").containsEntry("name", "demo")
                .containsEntry("auth_required", true)
                .containsEntry("redirect_uri", "http://127.0.0.1:5173/mcp/oauth/callback");
        assertThat(String.valueOf(result.get("flow"))).isNotBlank();
        String page = String.valueOf(result.get("auth_url"));
        assertThat(page).startsWith(origin + "/authorize?tenant=1&response_type=code")
                .contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A5173%2Fmcp%2Foauth%2Fcallback")
                .contains("code_challenge_method=S256").contains("scope=read+write");
        assertThat(parameters(page.substring(page.indexOf('?') + 1))).containsEntry("client_id", "client-1")
                .containsEntry("resource", origin + "/mcp");
        Map<?, ?> registration = MAPPER.readValue(bodies("/register").get(0), Map.class);
        assertThat(registration.get("token_endpoint_auth_method")).isEqualTo("none");
        assertThat(registration.get("redirect_uris"))
                .isEqualTo(List.of("http://127.0.0.1:5173/mcp/oauth/callback"));
    }

    @Test
    void complete_validCallback_exchangesCodeAndStoresTokensEncrypted() throws Exception {
        String page = String.valueOf(start(personal, "demo").get("auth_url"));
        Map<String, String> sent = parameters(page.substring(page.indexOf('?') + 1));

        assertThat(newOAuth().complete(Map.of("state", sent.get("state"), "code", "code-1"))).isTrue();

        Map<String, String> form = parameters(bodies("/token").get(0));
        assertThat(form).containsEntry("grant_type", "authorization_code").containsEntry("code", "code-1")
                .containsEntry("client_id", "client-1").containsEntry("resource", origin + "/mcp")
                .containsEntry("redirect_uri", "http://127.0.0.1:5173/mcp/oauth/callback");
        assertThat(sha256(form.get("code_verifier"))).isEqualTo(sent.get("code_challenge"));
        assertThat(oauth.accessToken(personal, item(personal, "demo"))).contains("access-1");
        assertThat(everythingStored()).doesNotContain("access-1", "refresh-1", form.get("code_verifier"),
                sent.get("state"));
    }

    @Test
    void complete_sameCallbackTwice_isRefusedTheSecondTime() throws Exception {
        String state = state(start(personal, "demo"));
        oauth.complete(Map.of("state", state, "code", "code-1"));

        assertThat(failureOf(Map.of("state", state, "code", "code-1"))).isEqualTo("OAuth flow is unknown or expired");
        assertThat(bodies("/token")).hasSize(1);
    }

    @Test
    void complete_refusedOrIncompleteCallback_endsTheLogin() throws Exception {
        String refused = state(start(personal, "demo"));
        assertThat(failureOf(Map.of("state", refused, "error", "access_denied")))
                .isEqualTo("MCP 'demo' authorization failed: access_denied");
        assertThat(failureOf(Map.of("state", refused, "code", "code-1"))).contains("unknown or expired");

        assertThat(failureOf(Map.of("state", state(start(personal, "demo")), "error", "<script>")))
                .isEqualTo("MCP 'demo' authorization failed: unknown error");
        assertThat(failureOf(Map.of("state", state(start(personal, "demo")))))
                .isEqualTo("OAuth callback is missing the authorization code");
        assertThat(failureOf(Map.of("state", state(start(personal, "demo")), "code", "c", "iss", "https://other")))
                .isEqualTo("OAuth issuer mismatch");
        assertThat(bodies("/token")).isEmpty();
    }

    @Test
    void complete_afterTenMinutes_isRefused() throws Exception {
        String state = state(start(personal, "demo"));
        clock.advance(Duration.ofMinutes(10).plusMillis(1));

        assertThat(failureOf(Map.of("state", state, "code", "code-1"))).contains("unknown or expired");
        assertThat(bodies("/token")).isEmpty();
    }

    @Test
    void complete_refusedCode_storesNothing() throws Exception {
        String state = state(start(personal, "demo"));
        reply("/token", 400, json(Map.of("error", "invalid_grant", "error_description", "secret-detail")));

        assertThat(failureOf(Map.of("state", state, "code", "c"))).isEqualTo("OAuth token exchange failed (400)");
        assertThat(oauth.accessToken(personal, item(personal, "demo"))).isEmpty();
    }

    @Test
    void complete_redirectingTokenEndpoint_isNotFollowed() throws Exception {
        String state = state(start(personal, "demo"));
        reply("/token", 307, "").location = origin + "/elsewhere";

        assertThat(failureOf(Map.of("state", state, "code", "c"))).isEqualTo("OAuth token exchange failed (307)");
        assertThat(bodies("/elsewhere")).isEmpty();
    }

    @Test
    void complete_afterForgetDuringExchange_doesNotLogInAgain() throws Exception {
        String state = state(start(personal, "demo"));
        McpPackage demo = item(personal, "demo");
        replies.get("/token").before = () -> oauth.forget(personal, demo);

        assertThat(failureOf(Map.of("state", state, "code", "c")))
                .isEqualTo("OAuth connection was disconnected or superseded");
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        assertThat(bodies("/revoke")).as("nobody can use the tokens that came too late")
                .anyMatch(body -> body.contains("token=access-1")).anyMatch(body -> body.contains("token=refresh-1"));
    }

    @Test
    void complete_tokensCannotBeStored_revokesThem() throws Exception {
        String state = state(start(personal, "demo"));
        // A directory in the place of the file: replacing it fails on every system and for every user.
        Path grant = new McpCredentialStore(personal.mcpDirectory()).fileOf("oauth:demo");
        Files.createDirectories(grant.resolve("occupied"));

        assertThat(failureOf(Map.of("state", state, "code", "c")))
                .isEqualTo("OAuth credential storage failed; retry authorization");
        assertThat(bodies("/revoke")).hasSize(2);
    }

    @Test
    void withdraw_loginUnderWay_endsItAndKeepsAnEarlierGrant() throws Exception {
        logIn();
        String state = state(start(personal, "demo"));
        McpPackage demo = item(personal, "demo");

        oauth.withdraw(personal, demo);

        assertThat(failureOf(Map.of("state", state, "code", "c"))).contains("unknown or expired");
        assertThat(oauth.accessToken(personal, demo)).contains("access-1");
        assertThat(bodies("/revoke")).isEmpty();
    }

    @Test
    void start_secondLoginOfPackage_replacesTheFirst() throws Exception {
        String first = state(start(personal, "demo"));
        String second = state(start(personal, "demo"));

        assertThat(failureOf(Map.of("state", first, "code", "c"))).contains("unknown or expired");
        assertThat(oauth.complete(Map.of("state", second, "code", "c"))).isTrue();
    }

    @Test
    void complete_tenantLogin_storesTokensOfThatTenantOnly() throws Exception {
        ExtensionPaths tenant = ExtensionPaths.enterprise(data, TENANT);
        ExtensionPaths other = ExtensionPaths.enterprise(data, "f".repeat(32));
        String state = state(start(tenant, "demo"));
        start(other, "demo");
        assertThat(state).startsWith(TENANT + ".");

        String random = state.substring(state.indexOf('.') + 1);
        for (String forged : List.of(other.scope() + "." + random, random, "../" + TENANT + "." + random,
                "a".repeat(32) + "." + random, "." + random, "")) {
            assertThat(failureOf(Map.of("state", forged, "code", "c"))).contains("unknown or expired");
        }
        assertThat(data.resolve("profile/profile_" + "a".repeat(32))).doesNotExist();

        assertThat(oauth.complete(Map.of("state", state, "code", "c"))).isTrue();
        assertThat(oauth.accessToken(tenant, item(tenant, "demo"))).contains("access-1");
        assertThat(oauth.accessToken(other, item(other, "demo"))).isEmpty();
    }

    @Test
    void start_tenantAndInternalServer_isRefusedWithoutRequest() throws Exception {
        ExtensionPaths tenant = ExtensionPaths.enterprise(data, TENANT);
        McpOAuth real = new McpOAuth(new ExtensionPathResolver(data), clock);

        assertThat(startFailure(real, tenant, item(tenant, "demo"), CALLBACK))
                .isEqualTo("OAuth endpoints must be HTTPS URLs without credentials or fragments");
        McpPackage internal = install(tenant, "internal", "https://127.0.0.1:" + server.getAddress().getPort(), "{}",
                "{\"client_name\":\"Demo\"}");
        assertThat(startFailure(real, tenant, internal, CALLBACK))
                .isEqualTo("OAuth endpoints must be public addresses");
        assertThat(requests).isEmpty();
    }

    @Test
    void accessToken_expired_isRenewedOnceForAllCallers() throws Exception {
        logIn();
        clock.advance(Duration.ofSeconds(3571));
        reply("/token", 200, json(Map.of("access_token", "access-2", "expires_in", "3600")));
        McpPackage demo = item(personal, "demo");
        int callers = 8;
        CountDownLatch ready = new CountDownLatch(callers);
        ExecutorService pool = pool(callers);
        try {
            List<Future<Optional<String>>> answers = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                answers.add(pool.submit(() -> {
                    ready.countDown();
                    ready.await();
                    return oauth.accessToken(personal, demo);
                }));
            }
            for (Future<Optional<String>> answer : answers) {
                assertThat(answer.get(30, TimeUnit.SECONDS)).contains("access-2");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(bodies("/token")).hasSize(2);
        assertThat(parameters(bodies("/token").get(1))).containsEntry("grant_type", "refresh_token")
                .containsEntry("refresh_token", "refresh-1").containsEntry("resource", origin + "/mcp");

        clock.advance(Duration.ofHours(2));
        oauth.accessToken(personal, demo);
        assertThat(parameters(bodies("/token").get(2))).as("the old refresh token stays when none is sent")
                .containsEntry("refresh_token", "refresh-1");
    }

    @Test
    void accessToken_refusedRefreshToken_meansLoggedOut() throws Exception {
        logIn();
        clock.advance(Duration.ofHours(2));
        reply("/token", 400, json(Map.of("error", "invalid_grant")));
        McpPackage demo = item(personal, "demo");

        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        assertThat(bodies("/token")).as("the second call has nothing left to renew").hasSize(2);
    }

    @Test
    void accessToken_serverFailsOnce_keepsTheLogin() throws Exception {
        logIn();
        clock.advance(Duration.ofHours(2));
        McpPackage demo = item(personal, "demo");
        reply("/token", 503, "busy");
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        clock.advance(Duration.ofSeconds(59));
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        assertThat(bodies("/token")).as("a failure is not repeated by every message").hasSize(2);

        clock.advance(Duration.ofSeconds(1));
        reply("/token", 200, json(Map.of("access_token", "access-2")));
        assertThat(oauth.accessToken(personal, demo)).contains("access-2");
    }

    @ParameterizedTest
    @CsvSource({"3600, 2999, 3000", "60, 29, 30"})
    void accessToken_endsSoon_isRenewedWhileStillValid(int lifetime, int early, int due) throws Exception {
        reply("/token", 200, json(Map.of("access_token", "access-1", "refresh_token", "refresh-1", "expires_in",
                lifetime)));
        logIn();
        McpPackage demo = item(personal, "demo");
        reply("/token", 200, json(Map.of("access_token", "access-2", "expires_in", lifetime)));

        clock.advance(Duration.ofSeconds(early));
        assertThat(oauth.accessToken(personal, demo)).contains("access-1");
        clock.advance(Duration.ofSeconds(due - early));
        assertThat(oauth.accessToken(personal, demo)).contains("access-2");
    }

    @ParameterizedTest
    @CsvSource({"503, busy", "400, invalid_grant"})
    void accessToken_renewalFailsWhileTokenIsValid_returnsThePresentToken(int status, String error)
            throws Exception {
        logIn();
        clock.advance(Duration.ofSeconds(3590));
        reply("/token", status, json(Map.of("error", error)));
        McpPackage demo = item(personal, "demo");

        assertThat(oauth.accessToken(personal, demo)).contains("access-1");
        assertThat(oauth.accessToken(personal, demo)).contains("access-1");
        assertThat(bodies("/token")).hasSize(2);
        clock.advance(Duration.ofSeconds(10));
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
    }

    @Test
    void accessToken_recordWithoutLifetime_isRenewedTenMinutesBeforeEnd() throws Exception {
        long end = clock.millis() + Duration.ofHours(1).toMillis();
        new McpCredentialStore(personal.mcpDirectory()).save("oauth:demo", Map.of("json", json(Map.of("clientId", "c",
                "resource", origin + "/mcp", "tokenEndpoint", origin + "/token", "revocationEndpoint", "",
                "accessToken", "old", "refreshToken", "refresh-1", "expiresAt", end))));
        McpPackage demo = item(personal, "demo");

        clock.advance(Duration.ofMinutes(49));
        assertThat(oauth.accessToken(personal, demo)).contains("old");
        clock.advance(Duration.ofMinutes(1));
        assertThat(oauth.accessToken(personal, demo)).contains("access-1");
    }

    @Test
    void rejected_tokenWithoutEnd_isRenewedAtTheNextUse() throws Exception {
        reply("/token", 200, json(Map.of("access_token", "access-1", "refresh_token", "refresh-1")));
        logIn();
        McpPackage demo = item(personal, "demo");
        clock.advance(Duration.ofDays(30));
        assertThat(oauth.accessToken(personal, demo)).contains("access-1");
        reply("/token", 503, "");
        oauth.rejected(personal, demo);
        assertThat(oauth.accessToken(personal, demo)).as("a refused token is not offered again").isEmpty();

        reply("/token", 200, json(Map.of("access_token", "access-2")));
        oauth.rejected(personal, demo);

        assertThat(oauth.accessToken(personal, demo)).as("no pause after the refusal").contains("access-2");
        assertThat(parameters(bodies("/token").get(2))).containsEntry("refresh_token", "refresh-1");
    }

    @Test
    void rejected_duringRenewal_keepsTheNewToken() throws Exception {
        logIn();
        clock.advance(Duration.ofHours(2));
        McpPackage demo = item(personal, "demo");
        reply("/token", 200, json(Map.of("access_token", "access-2", "refresh_token", "refresh-2"))).before =
                () -> oauth.rejected(personal, demo);

        assertThat(oauth.accessToken(personal, demo)).contains("access-2");
        assertThat(oauth.accessToken(personal, demo)).contains("access-2");
        assertThat(bodies("/revoke")).isEmpty();
    }

    @Test
    void complete_newLoginAfterFailedRenewal_endsThePause() throws Exception {
        logIn();
        clock.advance(Duration.ofHours(2));
        McpPackage demo = item(personal, "demo");
        reply("/token", 503, "");
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        reply("/token", 200, json(Map.of("access_token", "access-2", "refresh_token", "refresh-2", "expires_in", 20)));
        logIn();
        reply("/token", 200, json(Map.of("access_token", "access-3")));
        clock.advance(Duration.ofSeconds(15));

        assertThat(oauth.accessToken(personal, demo)).contains("access-3");
    }

    @Test
    void accessToken_forgottenDuringRenewal_staysGoneAndNewTokenIsRevoked() throws Exception {
        logIn();
        clock.advance(Duration.ofHours(2));
        McpPackage demo = item(personal, "demo");
        reply("/token", 200, json(Map.of("access_token", "access-2"))).before = () -> oauth.forget(personal, demo);

        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
        assertThat(bodies("/revoke")).anyMatch(body -> body.contains("token=access-2"));
    }

    @Test
    void accessToken_packageNowPointsToAnotherServer_isWithheld() throws Exception {
        logIn();
        McpPackage changed = install(personal, "demo", "https://example.com/mcp", "{}", "{\"client_name\":\"Demo\"}");

        assertThat(oauth.accessToken(personal, changed)).isEmpty();
    }

    @Test
    void forget_serverFails_stillRevokesBothTokensAndDeletesThem() throws Exception {
        logIn();
        reply("/revoke", 500, "");
        McpPackage demo = item(personal, "demo");

        oauth.forget(personal, demo);

        assertThat(bodies("/revoke")).hasSize(2);
        assertThat(parameters(bodies("/revoke").get(0))).containsEntry("token", "refresh-1")
                .containsEntry("token_type_hint", "refresh_token").containsEntry("client_id", "client-1");
        assertThat(parameters(bodies("/revoke").get(1))).containsEntry("token", "access-1");
        assertThat(oauth.accessToken(personal, demo)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:5173", "https://example.com:5173", "https://127.0.0.1:19000",
            "http://127.0.0.1", "http://127.0.0.1:0", "http://127.0.0.1:65536", "http://127.0.0.1:19000?code=x",
            "http://127.0.0.1:19000/mcp/oauth/callback", "http://127.0.0.1:19000#x", "http://127.0.0.1:invalid",
            "http://[invalid:19000"})
    void start_callbackIsNoLoopbackBase_isRefusedEvenWithoutPackage(String callback) {
        assertThat(startFailure(oauth, personal, null, callback))
                .isEqualTo("OAuth callback must be a loopback base URL");
        assertThat(requests).isEmpty();
    }

    @Test
    void start_withoutCallbackOrPackage_isRefused() {
        McpRequestException missing = catchThrowableOfType(
                () -> oauth.start(personal, null, Map.of("name", "demo")), McpRequestException.class);
        assertThat(missing.code()).isEqualTo("MCP_BAD_REQUEST");
        assertThat(missing).hasMessage("callback_url is required");
        assertThat(startFailure(oauth, personal, null, CALLBACK))
                .isEqualTo("MCP 'demo' does not support host OAuth without a package declaration");
    }

    @Test
    void start_canvaWithoutDeclaration_usesItsKnownServerAndAddress() throws Exception {
        String canva = "https://mcp.canva.cn";
        McpOAuthHttp access = mock(McpOAuthHttp.class);
        when(access.secure(anyString())).thenAnswer(call -> URI.create(call.getArgument(0)));
        when(access.get(canva + "/.well-known/oauth-protected-resource"))
                .thenReturn(ok(json(Map.of("authorization_servers", List.of(canva)))));
        when(access.get(canva + "/.well-known/oauth-authorization-server"))
                .thenReturn(ok(json(Map.of("authorization_endpoint", canva + "/authorize",
                        "token_endpoint", canva + "/token", "registration_endpoint", canva + "/register",
                        "response_types_supported", List.of("code"),
                        "token_endpoint_auth_methods_supported", List.of("none")))));
        when(access.postJson(eq(canva + "/register"), any())).thenReturn(ok(json(Map.of("client_id", "client-1"))));

        Map<String, Object> result = new McpOAuth(new ExtensionPathResolver(data), clock, scope -> access)
                .start(personal, install(personal, "canva", canva + "/mcp", "{}", null),
                        Map.of("name", "canva", "callback_url", CALLBACK)).getResult();

        assertThat(result).containsEntry("name", "canva")
                .containsEntry("redirect_uri", "http://127.0.0.1:19000/mcp/oauth/callback");
        assertThat(String.valueOf(result.get("auth_url"))).startsWith(canva + "/authorize?")
                .contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A19000%2Fmcp%2Foauth%2Fcallback")
                .contains("code_challenge_method=S256").contains("scope=profile%3Aread+design%3Ameta%3Aread+");
    }

    @Test
    void start_wrongDeclaration_isRefused() throws Exception {
        String url = origin + "/mcp";
        assertThat(startFailure(oauth, personal, install(personal, "a", url, "{}", null), CALLBACK))
                .isEqualTo("MCP 'a' does not support host OAuth without a package declaration");
        assertThat(startFailure(oauth, personal, install(personal, "b", url, "{}", "{\"client_name\":\" \"}"),
                CALLBACK)).isEqualTo("OAuth client_name must be a non-empty string");
        assertThat(startFailure(oauth, personal,
                install(personal, "c", url, "{}", "{\"client_name\":\"C\",\"scopes\":[\"a b\"]}"), CALLBACK))
                .isEqualTo("OAuth scopes must be a list of scope tokens");
        assertThat(startFailure(oauth, personal,
                install(personal, "d", url, "{\"authorization\":\"x\"}", "{\"client_name\":\"C\"}"), CALLBACK))
                .isEqualTo("OAuth packages must not supply a static Authorization header");
        assertThat(requests).isEmpty();
    }

    @Test
    void start_challengeNamesNoDocument_triesTheKnownPlaces() throws Exception {
        replies.get("/mcp").challenge = "Basic realm=\"x, Bearer resource_metadata=y\"";
        reply("/.well-known/oauth-protected-resource", 200, replies.get("/resource").body);

        start(personal, "demo");

        assertThat(requests).extracting(Seen::path).containsSubsequence("/.well-known/oauth-protected-resource/mcp",
                "/.well-known/oauth-protected-resource");
        assertThat(bodies("/resource")).isEmpty();
    }

    @Test
    void start_serverMetadataNotAcceptable_isRefused() throws Exception {
        reply("/resource", 200, json(Map.of("resource", origin + "/other")));
        assertThat(demoFailure()).isEqualTo("OAuth resource metadata does not match the configured MCP URL");
        reply("/resource", 404, "");
        assertThat(demoFailure()).isEqualTo("Advertised OAuth resource metadata is unavailable");
        reply("/resource", 200, json(Map.of("resource", origin + "/mcp", "authorization_servers",
                List.of(origin + "/as", "https://b"))));
        assertThat(demoFailure()).isEqualTo("Only one MCP authorization server is supported");
        reply("/resource", 200, json(Map.of("resource", origin + "/mcp", "authorization_servers",
                List.of(origin + "/as"))));
        reply("/register", 403, "");
        assertThat(demoFailure()).isEqualTo("OAuth client registration failed (403)");
        reply("/register", 200, "{}");
        assertThat(demoFailure()).isEqualTo("OAuth client registration returned no client_id");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "issuer | https://other | OAuth issuer mismatch",
            "token_endpoint | | OAuth metadata missing: token_endpoint",
            "token_endpoint | http://example.com/t | OAuth endpoints must be HTTPS URLs without credentials or"
                    + " fragments",
            "revocation_endpoint | https://u:p@example.com | OAuth endpoints must be HTTPS URLs without credentials or"
                    + " fragments",
            "response_types_supported | token | OAuth server does not support the authorization code flow",
            "token_endpoint_auth_methods_supported | basic | OAuth server does not support public clients",
            "code_challenge_methods_supported | plain | OAuth server does not support PKCE S256"})
    void start_metadataFieldNotAcceptable_isRefused(String field, String value, String expected) throws Exception {
        Map<String, Object> metadata = new LinkedHashMap<>(MAPPER.readValue(serverMetadata(), Map.class));
        metadata.put(field, field.endsWith("supported") ? List.of(value) : value);
        reply("/.well-known/oauth-authorization-server/as", 200, MAPPER.writeValueAsString(metadata));

        assertThat(demoFailure()).isEqualTo(expected);
        assertThat(bodies("/register")).isEmpty();
    }

    @Test
    void start_serverNotReachable_isInternalFailureWithoutAddress() throws Exception {
        McpPackage demo = item(personal, "demo");
        server.stop(0);

        McpRequestException failure = catchThrowableOfType(() -> oauth.start(personal, demo,
                Map.of("name", "demo", "callback_url", CALLBACK)), McpRequestException.class);

        assertThat(failure.code()).isEqualTo("MCP_INTERNAL");
        assertThat(failure).hasMessage("OAuth server cannot be reached").hasNoCause();
    }

    @Test
    void begin_manyPackages_keepsABoundedNumber() {
        McpOAuthStore store = new McpOAuthStore(personal.mcpDirectory());
        McpOAuthDiscovery.Server target = new McpOAuthDiscovery.Server("i", "a", "t", "r", "");
        for (int i = 0; i <= McpOAuthStore.MAX_FLOWS; i++) {
            store.begin(new McpOAuthStore.Pending("p" + i, target, "r", "c", "u", "state" + i, "v", 1, false));
        }
        assertThat(store.claim("state0", 1)).isEmpty();
        assertThat(store.claim("state1", 1)).isPresent();
        assertThat(store.claim("state" + McpOAuthStore.MAX_FLOWS, 1)).isPresent();
    }

    private static ExecutorService pool(int threads) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(100),
                task -> new Thread(task, "oauth-test"));
    }

    private McpOAuth newOAuth() {
        McpOAuthHttp access = access();
        Function<String, McpOAuthHttp> loopbackForAll = scope -> access;
        return new McpOAuth(new ExtensionPathResolver(data), clock, loopbackForAll);
    }

    private static McpOAuthHttp access() {
        return new McpOAuthHttp(McpOAuthHttp.newClient(), McpOAuthHttp.TIMEOUT, false);
    }

    private static McpOAuthHttp.Answer ok(String body) {
        return new McpOAuthHttp.Answer(200, "", body.getBytes(StandardCharsets.UTF_8));
    }

    private void logIn() throws Exception {
        oauth.complete(Map.of("state", state(start(personal, "demo")), "code", "code-1"));
    }

    private Map<String, Object> start(ExtensionPaths user, String id) throws Exception {
        return oauth.start(user, item(user, id), Map.of("name", id, "callback_url", CALLBACK)).getResult();
    }

    private String demoFailure() throws Exception {
        return startFailure(oauth, personal, item(personal, "demo"), CALLBACK);
    }

    private static String startFailure(McpOAuth oauth, ExtensionPaths user, McpPackage item, String callback) {
        McpRequestException failure = catchThrowableOfType(() -> oauth.start(user, item,
                Map.of("name", "demo", "callback_url", callback)), McpRequestException.class);
        assertThat(failure.code()).isEqualTo("MCP_AUTH_FAILED");
        assertThat(failure.toResult().getDetails()).containsEntry("type", "connect_failed");
        return failure.getMessage();
    }

    private String failureOf(Map<String, Object> query) {
        McpRequestException failure = catchThrowableOfType(() -> oauth.complete(query), McpRequestException.class);
        assertThat(failure.code()).isEqualTo("MCP_INTERNAL");
        return failure.getMessage();
    }

    private McpPackage item(ExtensionPaths user, String id) throws Exception {
        return install(user, id, origin + "/mcp", "{}",
                "{\"client_name\":\"Demo\",\"scopes\":[\"read\",\"write\"]}");
    }

    private static McpPackage install(ExtensionPaths user, String id, String url, String headers, String declaration)
            throws Exception {
        Path root = Files.createDirectories(user.mcpDirectory().resolve("mcp_hub").resolve(id));
        Files.writeString(root.resolve("mcp.json"), "{\"mcpServers\":{\"s\":{\"url\":\"" + url + "\",\"headers\":"
                + headers + "}}}");
        Files.writeString(root.resolve("manifest.json"), "{\"package_type\":\"mcp\",\"name\":\"" + id
                + "\",\"integration\":{\"type\":\"remote-mcp\",\"file\":\"mcp.json\"},"
                + "\"credentials\":{\"type\":\"oauth\"}" + (declaration == null ? "" : ",\"oauth\":" + declaration)
                + "}");
        return McpPackages.read(root, "hub");
    }

    private String serverMetadata() throws IOException {
        return json(Map.of("issuer", origin + "/as", "authorization_endpoint", origin + "/authorize?tenant=1",
                "token_endpoint", origin + "/token", "registration_endpoint", origin + "/register",
                "revocation_endpoint", origin + "/revoke", "response_types_supported", List.of("code"),
                "token_endpoint_auth_methods_supported", List.of("none")));
    }

    private static String json(Map<String, ?> fields) throws IOException {
        return MAPPER.writeValueAsString(fields);
    }

    private static String state(Map<String, Object> started) {
        String page = String.valueOf(started.get("auth_url"));
        return parameters(page.substring(page.indexOf('?') + 1)).get("state");
    }

    private static Map<String, String> parameters(String encoded) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String pair : encoded.split("&")) {
            String[] parts = pair.split("=", 2);
            result.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return result;
    }

    private static String sha256(String text) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII)));
    }

    private String everythingStored() throws IOException {
        StringBuilder result = new StringBuilder();
        try (Stream<Path> files = Files.walk(personal.mcpDirectory())) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                result.append(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
            }
        }
        return result.toString();
    }

    private List<String> bodies(String path) {
        return requests.stream().filter(seen -> seen.path().equals(path)).map(Seen::body).toList();
    }

    private Reply reply(String path, int status, String body) {
        Reply reply = new Reply(status, body);
        synchronized (replies) {
            replies.put(path, reply);
        }
        return reply;
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            requests.add(new Seen(path, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Reply reply;
            synchronized (replies) {
                reply = replies.getOrDefault(path, new Reply(404, ""));
            }
            if (reply.before != null) {
                reply.before.run();
            }
            if (reply.challenge != null) {
                exchange.getResponseHeaders().add("WWW-Authenticate", reply.challenge);
            }
            if (reply.location != null) {
                exchange.getResponseHeaders().add("Location", reply.location);
            }
            byte[] body = reply.body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        }
    }

    /** A request the server received. */
    private record Seen(String path, String body) {
    }

    /** What the server answers on one path. */
    private static final class Reply {
        private final int status;
        private final String body;
        private volatile String challenge;
        private volatile String location;
        private volatile Runnable before;

        Reply(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    /** A clock the test moves. */
    private static final class MovingClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-28T00:00:00Z");

        void advance(Duration time) {
            now = now.plus(time);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
