/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static com.openjiuwen.manager.identity.core.federation.OidcTestRuntime.BROWSER;
import static com.openjiuwen.manager.identity.core.federation.OidcTestRuntime.CALLBACK;
import static com.openjiuwen.manager.identity.core.federation.OidcTestRuntime.ISSUER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService.CallbackOutcome;
import com.openjiuwen.manager.identity.core.federation.oidc.TestJwts;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.runtime.service.FederationError;
import com.openjiuwen.runtime.service.UnknownFederationConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Port of the service-level cases of identity_center/tests/unit_tests/test_oidc_federation.py for
 * {@code identity_center/core/federation/login_service.py} ({@link IdentityFederationService} and the module
 * helpers in {@link LoginService}): browser binding, PKCE, single-use state and codes, token sealing, browser PKCE
 * token login and surface isolation, using real RSA JWTs and a transactional SQLite database.
 *
 * @since 2026-12-18
 */
class LoginServiceTest {
    @TempDir
    Path dir;

    private OidcTestRuntime rt;

    @BeforeEach
    void setUp() {
        rt = new OidcTestRuntime(dir);
    }

    @AfterEach
    void tearDown() {
        rt.close();
    }

    private CallbackOutcome complete(IdentityFederationService service, Map<String, String> callback,
            String binding, String surface) {
        return service.completeCallback("keycloak", callback, binding, surface, rt.issuers);
    }

    private static String federationCode(String target) {
        return OidcTestRuntime.query(target).get("federation_code").get(0);
    }

    private static String sha256Url(String value) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException(exc);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    void completeCallback_browserBindingAndPkce_singleUseWithStableSubject() {
        // Given a started login
        OidcTestRuntime.Begin begin = rt.begin(rt.service, "user");
        Map<String, List<String>> query = OidcTestRuntime.query(begin.url());
        String verifier = String.valueOf(begin.data().get("oidc_verifier"));
        assertThat(query.get("code_challenge")).containsExactly(sha256Url(verifier));
        assertThat(query.get("code_challenge_method")).containsExactly("S256");
        assertThat(begin.url()).doesNotContain(verifier);
        assertThat(TestJwts.json(begin.data())).doesNotContain(BROWSER);

        // When the callback arrives without or from another browser / Then it fails before contacting the issuer
        List<String> before = new ArrayList<>(rt.calls);
        for (String binding : new String[] {null, "different-browser"}) {
            assertThatThrownBy(() -> complete(rt.service, begin.callback(), binding, null))
                    .isInstanceOf(FederationError.class).hasMessageContaining("browser");
        }
        assertThat(rt.calls).isEqualTo(before);

        // When the initiating browser completes / Then the code is bound to it and single-use
        CallbackOutcome outcome = complete(rt.service, begin.callback(), BROWSER, null);
        String code = federationCode(outcome.redirectUrl());
        assertThat(rt.service.exchangeCode(code, "user", null, rt.issuers).error())
                .isEqualTo("invalid_federation_code");
        assertThat(rt.service.exchangeCode(code, "user", BROWSER, rt.issuers).isError()).isFalse();
        assertThat(rt.service.exchangeCode(code, "user", BROWSER, rt.issuers).error())
                .isEqualTo("invalid_federation_code");
        assertThatThrownBy(() -> complete(rt.service, begin.callback(), BROWSER, null))
                .isInstanceOf(FederationError.class).hasMessageContaining("missing or expired");

        // When the same subject logs in again with changed directory claims / Then the same user is updated
        rt.mutations.put("preferred_username", "alice-renamed");
        CallbackOutcome again = complete(rt.service, rt.begin(rt.service, "user").callback(), BROWSER, null);
        String userId = outcome.principal().userId();
        assertThat(again.principal().userId()).isEqualTo(userId);
        Map<String, Object> user = rt.handler.get("identity_user", Map.of("user_id", userId)).orElseThrow();
        assertThat(user.get("is_admin")).isEqualTo(false);
        Map<String, Object> attributes = map(rt.rows("federated_identity").get(0).get("attributes"));
        assertThat(attributes).containsEntry("preferred_username", "alice-renamed")
                .doesNotContainKeys("nonce", "access_token");

        // When a different verified subject shares email and username / Then accounts are not merged
        rt.mutations.put("sub", "subject-2");
        CallbackOutcome other = complete(rt.service, rt.begin(rt.service, "user").callback(), BROWSER, null);
        assertThat(other.principal().userId()).isNotEqualTo(userId);
    }

    @Test
    void completeCallback_parallelCallback_exchangesUpstreamCodeOnce() throws InterruptedException {
        // Given a callback whose token request is held at the issuer
        OidcTestRuntime.Begin begin = rt.begin(rt.service, "user");
        rt.tokenEntered = new CountDownLatch(1);
        rt.tokenRelease = new CountDownLatch(1);
        AtomicReference<Object> first = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                first.set(complete(rt.service, begin.callback(), BROWSER, null));
            } catch (FederationError exc) {
                first.set(exc);
            }
        }, "parallel-callback");
        worker.start();
        try {
            assertThat(rt.tokenEntered.await(3, TimeUnit.SECONDS)).isTrue();

            // When the same callback is replayed meanwhile / Then the state is already consumed
            assertThatThrownBy(() -> complete(rt.service, begin.callback(), BROWSER, null))
                    .isInstanceOf(FederationError.class).hasMessageContaining("missing or expired");
        } finally {
            rt.tokenRelease.countDown();
        }
        worker.join(10_000);

        // Then the first callback succeeds and the issuer saw a single token request
        assertThat(first.get()).isInstanceOf(CallbackOutcome.class);
        assertThat(((CallbackOutcome) first.get()).redirectUrl()).contains("federation_code=");
        assertThat(rt.callsEndingWith("/token")).isEqualTo(1);
    }

    @Test
    void exchangeCode_disabledLocalUser_isNotReactivatedBySso() {
        // Given a federated user disabled locally
        CallbackOutcome first = complete(rt.service, rt.begin(rt.service, "user").callback(), BROWSER, null);
        String userId = first.principal().userId();
        rt.handler.update("identity_user", Map.of("user_id", userId), Map.of("status", "disabled"));

        // When the user signs in again through SSO
        CallbackOutcome again = complete(rt.service, rt.begin(rt.service, "user").callback(), BROWSER, null);
        AuthResult result = rt.service.exchangeCode(federationCode(again.redirectUrl()), "user", BROWSER, rt.issuers);

        // Then no tokens are issued and the user stays disabled
        assertThat(result.error()).isEqualTo("disabled");
        assertThat(rt.handler.get("identity_user", Map.of("user_id", userId)).orElseThrow().get("status"))
                .isEqualTo("disabled");
    }

    @Test
    void completeCallback_expiredStateOrFailedToken_createsNoUsers() {
        // Given an expired login state
        OidcTestRuntime.Begin expired = rt.begin(rt.service, "user");
        rt.expireLoginState(expired.callback().get("state"));

        // When / Then it is rejected before the token request
        assertThatThrownBy(() -> complete(rt.service, expired.callback(), BROWSER, null))
                .isInstanceOf(FederationError.class).hasMessageContaining("missing or expired");
        assertThat(rt.callsEndingWith("/token")).isZero();

        // When the ID token carries a forged nonce / Then the state is consumed and no identity is created
        OidcTestRuntime.Begin forged = rt.begin(rt.service, "user");
        rt.mutations.put("nonce", "forged-nonce");
        assertThatThrownBy(() -> complete(rt.service, forged.callback(), BROWSER, null))
                .isInstanceOf(FederationError.class);
        assertThat(rt.handler.get("federation_login_state", Map.of("request_id", forged.callback().get("state"))))
                .isEmpty();
        assertThat(rt.rows("federated_identity")).isEmpty();
    }

    static Stream<Map<String, Object>> untrustedDiscovery() {
        return Stream.of(
                Map.of("issuer", "https://another.example.test"),
                Map.of("token_endpoint", "https://another.example.test/token"),
                Map.of("jwks_uri", "http://127.0.0.1/certs"),
                Map.of("code_challenge_methods_supported", List.of("plain")));
    }

    @ParameterizedTest
    @MethodSource("untrustedDiscovery")
    void beginLogin_untrustedDiscovery_cannotChangeIssuerOrSecretDestination(Map<String, Object> metadata) {
        // Given discovery metadata pointing elsewhere
        rt.metadata.putAll(metadata);

        // When / Then
        assertThatThrownBy(() -> rt.begin(rt.service, "user")).isInstanceOf(FederationError.class);
        assertThat(rt.callsEndingWith("/token")).isZero();
        assertThat(rt.rows("federation_login_state")).isEmpty();
    }

    @Test
    void exchangeCode_customerAccessToken_isSealedUntilBrowserExchange() throws Exception {
        // Given a completed callback
        CallbackOutcome outcome = complete(rt.service, rt.begin(rt.service, "user").callback(), BROWSER, null);

        // Then the stored code holds only a sealed customer token and never the upstream refresh token
        Map<String, Object> data = map(rt.rows("federation_login_code").get(0).get("data"));
        assertThat(TestJwts.json(data)).doesNotContain("never-deliver-upstream-refresh");
        assertThat(String.valueOf(map(data.get("federation")).get("access_token"))).doesNotStartWith("eyJ");

        // When the browser exchanges the code
        AuthResult result = rt.service.exchangeCode(federationCode(outcome.redirectUrl()), "user", BROWSER,
                rt.issuers);

        // Then the original customer token is handed off next to the local token
        Map<String, Object> bundle = result.bundle();
        Map<String, Object> federation = map(bundle.get("federation"));
        SignedJWT customer = SignedJWT.parse(String.valueOf(federation.get("access_token")));
        assertThat(customer.verify(new RSASSAVerifier((RSAPublicKey) rt.key.getPublic()))).isTrue();
        Map<String, Object> verified = customer.getJWTClaimsSet().toJSONObject();
        assertThat(verified).containsEntry("sub", "subject-1").containsEntry("iss", ISSUER);
        assertThat(customer.getJWTClaimsSet().getAudience()).containsExactly("egress_gateway");
        assertThat(((Number) bundle.get("federation_expires_at")).longValue())
                .isEqualTo(((Number) verified.get("exp")).longValue());
        assertThat(federation).containsEntry("user_id", outcome.principal().userId())
                .containsEntry("token_type", "Bearer").doesNotContainKey("refresh_token");
        assertThat(TestJwts.unverifiedClaims(String.valueOf(bundle.get("access_token"))).get("iss"))
                .isNotEqualTo(ISSUER);
    }

    // ------------------------------------------------------------------ browser PKCE connection

    private IdentityFederationService browser(String surface) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("name", "Enterprise");
        connection.put("flow", "browser_pkce");
        if (surface != null) {
            connection.put("surface", surface);
        }
        connection.put("claim_mapping", Map.of("display_name", "employee.full_name"));
        Map<String, String> extra = new HashMap<>();
        extra.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        return rt.service(OidcTestRuntime.connectionFileSettings(dir, connection, extra));
    }

    @Test
    void loginWithAccessToken_existingIdentity_isPreservedWithoutBackendExchange() {
        // Given an identity created by the server-code flow
        IdentityFederationService browser = browser("user");
        CallbackOutcome existing = complete(rt.service, rt.begin(rt.service, "user").callback(), BROWSER, null);
        rt.calls.clear();
        String token = rt.browserToken(Map.of());

        // When the browser signs in with an access token
        AuthResult result = browser.loginWithAccessToken("keycloak", token, "user", rt.issuers);

        // Then the same local user is used and the claim mapping applies
        String userId = existing.principal().userId();
        assertThat(TestJwts.unverifiedClaims(String.valueOf(result.bundle().get("access_token"))).get("sub"))
                .isEqualTo(userId);
        assertThat(map(result.bundle().get("federation"))).containsEntry("access_token", token);
        assertThat(rt.callsEndingWith("/token")).isZero();
        Map<String, Object> mapped = rt.handler.get("identity_user", Map.of("user_id", userId)).orElseThrow();
        assertThat(mapped.get("display_name")).isEqualTo("Employee One");
        assertThat(mapped.get("is_admin")).isEqualTo(false);
        assertThat(rt.rows("federated_identity")).hasSize(1);
        Map<String, Object> config = browser.browserConfiguration("keycloak");
        assertThat(config).containsEntry("client_id", "identity-center").containsEntry("flow", "browser_pkce");
        assertThat(TestJwts.json(config)).doesNotContain("secret");
        assertThatThrownBy(() -> browser.beginLogin("keycloak", "/auth", null, "user"))
                .isInstanceOf(FederationError.class).hasMessageContaining("server callback");
    }

    static Stream<Map<String, Object>> untrustedBrowserClaims() {
        long now = System.currentTimeMillis() / 1000;
        return Stream.of(
                Map.of("iss", "https://untrusted.example.test"),
                Map.of("aud", "wrong"),
                Map.of("azp", "another-client"),
                Map.of("exp", 1),
                Map.of("iat", now + 120),
                Map.of("sub", ""),
                Map.of("sub", 1),
                Map.of("typ", "ID"));
    }

    @ParameterizedTest
    @MethodSource("untrustedBrowserClaims")
    void loginWithAccessToken_untrustedToken_createsNoUsers(Map<String, Object> changes) {
        // Given a browser connection
        IdentityFederationService browser = browser("user");

        // When / Then
        assertThatThrownBy(() -> browser.loginWithAccessToken("keycloak", rt.browserToken(changes), "user",
                rt.issuers)).isInstanceOf(FederationError.class);
        assertThat(rt.rows("federated_identity")).isEmpty();
    }

    @Test
    void loginWithAccessToken_missingExpOrForgedSignature_rejected() {
        // Given a browser connection and tokens without exp
        IdentityFederationService browser = browser("user");
        Map<String, Object> claims = new LinkedHashMap<>(TestJwts.unverifiedClaims(rt.browserToken(Map.of())));
        claims.remove("exp");
        List<String> tokens = List.of(
                TestJwts.rs256(rt.key.getPrivate(), rt.kid, claims),
                TestJwts.rs256(TestJwts.rsaKeyPair().getPrivate(), rt.kid, claims),
                TestJwts.hs256("untrusted-hmac-secret-more-than-32-bytes", rt.kid, claims));

        // When / Then
        for (String token : tokens) {
            assertThatThrownBy(() -> browser.loginWithAccessToken("keycloak", token, "user", rt.issuers))
                    .isInstanceOf(FederationError.class);
        }
    }

    @Test
    void refreshTokenHandoff_bindingAndDisabledUser_enforced() {
        // Given a browser login
        IdentityFederationService browser = browser("user");
        String token = rt.browserToken(Map.of());
        AuthResult result = browser.loginWithAccessToken("keycloak", token, "user", rt.issuers);
        String uid = String.valueOf(map(result.bundle().get("federation")).get("user_id"));

        // When the same token is handed off for its user / Then it is returned
        assertThat(browser.refreshTokenHandoff("keycloak", token, uid, rt.issuers))
                .containsEntry("access_token", token);

        // When the token belongs to someone else, or the user differs / Then the handoff is refused
        assertThatThrownBy(() -> browser.refreshTokenHandoff("keycloak",
                rt.browserToken(Map.of("sub", "someone-else")), uid, rt.issuers))
                .isInstanceOf(FederationError.class).hasMessageContaining("active platform user");
        assertThatThrownBy(() -> browser.refreshTokenHandoff("keycloak", token, "another-local-user", rt.issuers))
                .isInstanceOf(FederationError.class);

        // When the user is disabled / Then neither login nor handoff work
        rt.handler.update("identity_user", Map.of("user_id", uid), Map.of("status", "disabled"));
        assertThat(browser.loginWithAccessToken("keycloak", token, "user", rt.issuers).error()).isEqualTo("disabled");
        assertThatThrownBy(() -> browser.refreshTokenHandoff("keycloak", token, uid, rt.issuers))
                .isInstanceOf(FederationError.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "manager"})
    void loginWithAccessToken_singleSurfaceConnection_keepsOriginalScope(String enabled) {
        // Given a connection restricted to one surface
        IdentityFederationService browser = browser(enabled);
        String other = "manager".equals(enabled) ? "user" : "manager";

        // Then only that surface is served
        assertThat(browser.supportsSurface("keycloak", enabled)).isTrue();
        assertThat(browser.supportsSurface("keycloak", other)).isFalse();
        assertThatThrownBy(() -> browser.loginWithAccessToken("keycloak", rt.browserToken(Map.of()), other,
                rt.issuers)).isInstanceOf(UnknownFederationConnection.class);
        AuthResult result = browser.loginWithAccessToken("keycloak", rt.browserToken(Map.of()), enabled, rt.issuers);
        assertThat(rt.tokens.decodeAccessToken(String.valueOf(result.bundle().get("access_token"))))
                .containsEntry("surface", enabled);
    }

    @Test
    void browserConfiguration_environmentBrowserFlow_worksWithoutLoginSecret() {
        // Given the legacy environment in browser mode
        Map<String, String> overrides = new HashMap<>();
        overrides.put("IDENTITY_FEDERATION_OIDC_FLOW", "browser_pkce");
        overrides.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        overrides.put("IDENTITY_FEDERATION_OIDC_REDIRECT_URI", "");
        Settings settings = OidcTestRuntime.settings(overrides);
        IdentityFederationService service = rt.service(settings);

        // When
        Map<String, Object> config = service.browserConfiguration("keycloak");
        AuthResult result = service.loginWithAccessToken("keycloak", rt.browserToken(Map.of()), "user", rt.issuers);

        // Then only public client parameters are exposed and no backend exchange happens
        assertThat(config).containsEntry("flow", "browser_pkce").containsEntry("authority", ISSUER)
                .containsEntry("client_id", "identity-center").doesNotContainKeys("client_secret", "redirect_uri");
        assertThat(map(result.bundle().get("federation"))).containsEntry("connection_id", "keycloak");
        assertThat(Connections.loadOidcConnections(settings).get(0).requireExp()).isTrue();
        assertThat(rt.callsEndingWith("/token")).isZero();
    }

    @Test
    void flow_ssoSettings_selectBrowserLoginWithoutFlow() {
        // Given SSO settings next to old backend credentials
        Settings settings = OidcTestRuntime.settings(Map.of(
                "IDENTITY_SSO_SERVER_URL", ISSUER,
                "IDENTITY_SSO_LOGIN_CLIENT_ID", "identity-center",
                "IDENTITY_SSO_TOKEN_AUDIENCE", "egress_gateway"));
        IdentityFederationService service = rt.service(settings);

        // When
        Map<String, Object> config = service.browserConfiguration("keycloak");
        AuthResult result = service.loginWithAccessToken("keycloak", rt.browserToken(Map.of()), "user", rt.issuers);

        // Then the browser flow is used and the backend credentials are never used or exposed
        assertThat(service.flow("keycloak")).isEqualTo("browser_pkce");
        assertThat(config).containsEntry("authority", ISSUER).containsEntry("client_id", "identity-center");
        assertThat(String.valueOf(map(result.bundle().get("federation")).get("access_token"))).isNotEmpty();
        assertThat(rt.callsEndingWith("/token")).isZero();
    }

    // ------------------------------------------------------------------ shared server-code connection

    private IdentityFederationService sharedServer(Map<String, Object> extra) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("flow", "server_code");
        connection.put("redirect_uri", CALLBACK);
        connection.put("client_secret", "unit-test-client-secret");
        connection.putAll(extra);
        return rt.service(OidcTestRuntime.connectionFileSettings(dir, connection, Map.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"<missing>", "unknown"})
    void completeCallback_missingOrInvalidStoredSurface_requiresNewLogin(String stored) {
        // Given a shared connection whose pending state lost its surface
        IdentityFederationService shared = sharedServer(Map.of());
        OidcTestRuntime.Begin begin = rt.begin(shared, "user");
        Map<String, Object> data = new LinkedHashMap<>(begin.data());
        if ("<missing>".equals(stored)) {
            data.remove("surface");
        } else {
            data.put("surface", stored);
        }
        String state = begin.callback().get("state");
        rt.handler.update("federation_login_state", Map.of("request_id", state), Map.of("data", data));

        // When / Then the state is consumed without contacting the issuer or issuing a code
        assertThatThrownBy(() -> complete(shared, begin.callback(), BROWSER, null))
                .isInstanceOf(FederationError.class).hasMessageContaining("invalid federation login surface");
        assertThat(rt.codes).containsKey(begin.callback().get("code"));
        assertThat(rt.handler.get("federation_login_state", Map.of("request_id", state))).isEmpty();
        assertThat(rt.rows("federation_login_code")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void completeCallback_sharedServerConnection_bindsCallbackAndCodeToInitiatingSurface(
            boolean separateCallbacks, boolean explicitSurface) {
        // Given a server-code connection serving both surfaces
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("name", "Keycloak");
        if (explicitSurface) {
            extra.put("surface", "manager,user");
        }
        if (separateCallbacks) {
            rt.callbacks.put("user", CALLBACK);
            rt.callbacks.put("manager", CALLBACK.replace("app.", "manager."));
            extra.put("redirect_uri", new LinkedHashMap<>(rt.callbacks));
        }
        IdentityFederationService service = sharedServer(extra);
        Set<String> subjects = new HashSet<>();
        for (String[] pair : new String[][] {{"manager", "user"}, {"user", "manager"}}) {
            String surface = pair[0];
            String other = pair[1];

            // When a login starts on one surface
            OidcTestRuntime.Begin begin = rt.begin(service, surface);
            assertThat(OidcTestRuntime.query(begin.url()).get("redirect_uri"))
                    .containsExactly(rt.callbacks.getOrDefault(surface, CALLBACK));
            Map<String, String> callback = new LinkedHashMap<>(begin.callback());
            callback.put("surface", other);

            // Then only that surface can complete it and redeem its code
            assertThatThrownBy(() -> complete(service, callback, BROWSER, other))
                    .isInstanceOf(FederationError.class).hasMessageContaining("surface mismatch");
            CallbackOutcome outcome = complete(service, callback, BROWSER, surface);
            String code = federationCode(outcome.redirectUrl());
            assertThat(service.exchangeCode(code, other, BROWSER, rt.issuers).error())
                    .isEqualTo("invalid_federation_code");
            AuthResult result = service.exchangeCode(code, surface, BROWSER, rt.issuers);
            Map<String, Object> claims = rt.tokens.decodeAccessToken(
                    String.valueOf(result.bundle().get("access_token")));
            assertThat(claims).containsEntry("surface", surface).containsEntry("sub", outcome.principal().userId());
            subjects.add(outcome.principal().userId());
        }
        assertThat(subjects).hasSize(1);
    }

    // ------------------------------------------------------------------ module helpers

    @Test
    void validateReturnTo_localLoginRoutes_matchPython() {
        // Given / When / Then: expected values computed with CPython urllib
        String login = "/portal/auth";
        assertThat(LoginService.validateReturnTo("", login)).isEqualTo("/auth");
        assertThat(LoginService.validateReturnTo(null, login)).isEqualTo("/auth");
        assertThat(LoginService.validateReturnTo("  /auth?next=a b  ", login)).isEqualTo("/auth?next=a b");
        assertThat(LoginService.validateReturnTo("/auth?", login)).isEqualTo("/auth");
        assertThat(LoginService.validateReturnTo("/portal/auth?x=1", login)).isEqualTo("/portal/auth?x=1");
        assertThat(LoginService.validateReturnTo("/auth?federation_error", login))
                .isEqualTo("/auth?federation_error");
        for (String invalid : List.of("//evil/auth", "https://evil/auth", "/auth#frag", "/auth?federation_code=1",
                "/other", "/auth?" + "x".repeat(600))) {
            assertThatThrownBy(() -> LoginService.validateReturnTo(invalid, login))
                    .isInstanceOf(FederationError.class)
                    .hasMessage("federation return_to must be a local login route");
        }
        assertThatThrownBy(() -> LoginService.validateReturnTo("//[abc/auth", login))
                .isNotInstanceOf(FederationError.class).hasMessage("Invalid IPv6 URL");
    }

    @Test
    void pyStripAndPySplit_pythonWhitespace_matchesStrMethods() {
        // Given / When / Then: expected values computed with CPython str.strip() / str.split()
        assertThat(LoginService.pyStrip("\u00a0\u2007 /auth\t\u202f\u0085\u3000")).isEqualTo("/auth");
        assertThat(LoginService.pyStrip("\u200b/auth")).isEqualTo("\u200b/auth");
        assertThat(LoginService.pySplit(" openid\u3000email\u00a0\u001cprofile  ")).containsExactly(
                "openid", "email", "profile");
        assertThat(LoginService.pySplit("   ")).isEmpty();
        assertThat(LoginService.validateReturnTo("\u00a0/auth?x=1\u00a0", "/auth")).isEqualTo("/auth?x=1");
        assertThat(LoginService.hashCode("\u00a0code\u00a0")).isEqualTo(LoginService.hashCode("code"));
    }

    @Test
    void appendQuery_existingQuery_isReencodedLikeUrlencode() {
        // Given / When / Then: expected value computed with CPython urllib
        assertThat(LoginService.appendQuery("/auth?x=a b&empty=&k=%2F~*", Map.of("federation_code", "a+b/c")))
                .isEqualTo("/auth?x=a+b&empty=&k=%2F~%2A&federation_code=a%2Bb%2Fc");
    }

    @Test
    void hashCodeAndMatchesBrowser_followPython() {
        // Given / When / Then
        assertThat(LoginService.hashCode(" code "))
                .isEqualTo("5694d08a2e53ffcae0c3103e5ad6f6076abd960eb1f8a56577040bc1028f702b");
        assertThat(LoginService.hashCode("   ")).isEmpty();
        Map<String, Object> data = Map.of("browser_hash", LoginService.hashCode(BROWSER));
        assertThat(LoginService.matchesBrowser(data, BROWSER)).isTrue();
        assertThat(LoginService.matchesBrowser(data, null)).isFalse();
        assertThat(LoginService.matchesBrowser(Map.of(), BROWSER)).isFalse();
        assertThatThrownBy(() -> LoginService.asUtc("2026-01-01")).isInstanceOf(FederationError.class);
        assertThat(LoginService.asUtc(LocalDateTime.of(2026, 1, 1, 0, 0)).toString())
                .isEqualTo("2026-01-01T00:00:00Z");
    }
}
