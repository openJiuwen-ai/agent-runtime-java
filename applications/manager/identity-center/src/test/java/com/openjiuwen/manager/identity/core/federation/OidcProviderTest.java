/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static com.openjiuwen.manager.identity.core.federation.OidcTestRuntime.ISSUER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.identity.core.federation.oidc.TestJwts;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;
import com.openjiuwen.runtime.service.FederationError;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.security.KeyPair;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Port of the provider-level cases of identity_center/tests/unit_tests/test_oidc_federation.py: ID token trust
 * claims, forged signatures and algorithms, key rotation and access tokens of the server-code provider
 * ({@code identity_center/core/federation/oidc_provider.py}).
 *
 * @since 2026-12-18
 */
class OidcProviderTest {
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

    /** {@code _consume_provider_bundle}. */
    private FederationAuthenticationResult consume(Map<String, Object> bundle, String nonce) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("oidc_nonce", nonce);
        context.put("oidc_verifier", "unit-test-pkce-verifier");
        String code = "unit-test-provider-code";
        rt.codes.put(code, context);
        rt.bundleOverride = bundle;
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("state", "unit-test-provider-state");
        parameters.put("code", code);
        parameters.put("iss", ISSUER);
        return rt.provider.consumeCallback(rt.service.connections().get(0),
                new ValidatedOidcCallback(parameters, context));
    }

    static Stream<Map<String, Object>> untrustedIdTokenClaims() {
        long now = System.currentTimeMillis() / 1000;
        return Stream.of(
                Map.of("iss", "https://untrusted.example.test"),
                Map.of("aud", "another-client"),
                Map.of("nonce", "wrong-nonce"),
                Map.of("exp", 1),
                Map.of("iat", now + 120),
                Map.of("azp", "another-client"),
                Map.of("aud", List.of("identity-center", "another-client")),
                Map.of("sub", ""),
                Map.of("at_hash", "forged-access-token-hash"));
    }

    @ParameterizedTest
    @MethodSource("untrustedIdTokenClaims")
    void consumeCallback_untrustedIdTokenClaim_rejected(Map<String, Object> changes) {
        // Given an ID token with one untrusted claim
        Map<String, Object> bundle = rt.bundle("expected-nonce", changes);

        // When / Then
        assertThatThrownBy(() -> consume(bundle, "expected-nonce"))
                .isInstanceOf(FederationError.class).hasMessageContaining("validation failed");
    }

    @Test
    void consumeCallback_forgedSignatureAndAlgorithm_rejectedWhileRotationIsAccepted() {
        // Given discovered metadata
        rt.provider.discovery();
        KeyPair otherKey = TestJwts.rsaKeyPair();
        List<Function<Map<String, Object>, String>> forgeries = List.of(
                claims -> TestJwts.rs256(otherKey.getPrivate(), rt.kid, claims),
                claims -> TestJwts.hs256("untrusted-hmac-secret-more-than-32-bytes", rt.kid, claims));

        // When ID tokens are signed by another key or with HMAC / Then they are rejected
        for (Function<Map<String, Object>, String> forgery : forgeries) {
            Map<String, Object> bundle = rt.bundle("n", Map.of(), forgery);
            assertThatThrownBy(() -> consume(bundle, "n")).isInstanceOf(FederationError.class);
        }

        // When the issuer rotates to that key / Then the rotated key is fetched once and accepted
        rt.key = otherKey;
        rt.kid = "rotated-key-2";
        FederationAuthenticationResult result = consume(rt.bundle("n", Map.of()), "n");
        assertThat(result.identity().externalSubject()).isEqualTo("subject-1");
        assertThat(rt.calls.stream().filter("/realms/customer/certs"::equals).count()).isEqualTo(2);
    }

    @Test
    void consumeCallback_validBundle_returnsTokenResultOnTheValidatedCallback() {
        // Given a valid token response for the expected nonce
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("oidc_nonce", "n");
        context.put("oidc_verifier", "unit-test-pkce-verifier");
        rt.codes.put("code-1", context);
        rt.bundleOverride = rt.bundle("n", Map.of("sid", "session-1"));
        ValidatedOidcCallback callback = new ValidatedOidcCallback(
                Map.of("state", "request-1", "code", "code-1"), context);

        // When
        FederationAuthenticationResult result = rt.provider.consumeCallback(rt.service.connections().get(0),
                callback);

        // Then the request id, identity, access expiry and session id are carried
        assertThat(result.authorizationRequestId()).isEqualTo("request-1");
        assertThat(result.identity().attributes()).containsEntry("groups", List.of("enterprise-admins"));
        FederationTokenResult token = callback.tokenResult().orElseThrow();
        assertThat(token.externalSid()).isEqualTo("session-1");
        assertThat(token.accessExpiresAt()).isNotNull();
        assertThat(token.tokenBundle()).containsKey("access_token");
    }

    @Test
    void consumeCallback_unvalidatedOrIncompleteCallback_rejected() {
        // Given / When / Then: plain parameters never reach the issuer
        assertThatThrownBy(() -> rt.provider.consumeCallback(rt.service.connections().get(0),
                Map.of("state", "s", "code", "c")))
                .isInstanceOf(FederationError.class).hasMessage("OIDC callback requires validated server state");
        Map<String, Object> context = Map.of("oidc_nonce", "n", "oidc_verifier", "v");
        assertThatThrownBy(() -> rt.provider.consumeCallback(rt.service.connections().get(0),
                new ValidatedOidcCallback(Map.of("state", "s", "code", "c", "error", "access_denied"), context)))
                .isInstanceOf(FederationError.class).hasMessage("OIDC authentication was not completed");
        assertThatThrownBy(() -> rt.provider.consumeCallback(rt.service.connections().get(0),
                new ValidatedOidcCallback(Map.of("state", "s", "code", "c", "iss", "https://other"), context)))
                .isInstanceOf(FederationError.class).hasMessage("OIDC authorization response issuer mismatch");
        assertThatThrownBy(() -> new ValidatedOidcCallback(Map.of(), Map.of("oidc_nonce", "n")))
                .isInstanceOf(FederationError.class).hasMessage("OIDC login context is invalid");
        assertThat(rt.calls).isEmpty();
    }

    private Map<String, Object> customerBundle(Map<String, Object> claims) {
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("token_type", "Bearer");
        bundle.put("access_token", TestJwts.rs256(rt.key.getPrivate(), rt.kid, claims));
        return bundle;
    }

    @Test
    void validateAccessToken_customerTokenWithoutExp_stillValidatesIssuerAndAudience() {
        // Given a legacy server-code connection and a token without exp
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("aud", "egress_gateway");
        claims.put("sub", "subject-1");
        claims.put("azp", "identity-center");
        claims.put("iat", System.currentTimeMillis() / 1000);
        Map<String, Object> bundle = customerBundle(claims);

        // When
        Map<String, Object> verified = rt.provider.validateAccessToken(bundle, "egress_gateway", "subject-1", null);

        // Then
        assertThat(verified).doesNotContainKey("exp");
        assertThatThrownBy(() -> rt.provider.validateAccessToken(bundle, "different-egress", "subject-1", null))
                .isInstanceOf(FederationError.class).hasMessageContaining("access token validation");
    }

    @Test
    void validateAccessToken_customerExpiredToken_isNotTreatedAsPermanent() {
        // Given an expired token
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("aud", "egress_gateway");
        claims.put("sub", "subject-1");
        claims.put("azp", "identity-center");
        claims.put("iat", now - 100);
        claims.put("exp", now - 1);

        // When / Then
        assertThatThrownBy(() -> rt.provider.validateAccessToken(
                customerBundle(claims), "egress_gateway", "subject-1", null))
                .isInstanceOf(FederationError.class).hasMessageContaining("access token validation");
    }

    @Test
    void constructor_redirectUriForAnotherConnection_rejected() {
        // Given a redirect URI that does not address this connection's callback
        Map<String, String> overrides = Map.of("IDENTITY_FEDERATION_OIDC_REDIRECT_URI",
                "https://app.example.test/idp/v1/auth/federation/other/callback");

        // When / Then
        assertThatThrownBy(() -> new OidcFederationProvider(rt.handler, OidcTestRuntime.settings(overrides)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("OIDC redirect URI must address this connection's Identity callback");
    }
}
