/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationError;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Port of identity_center/tests/unit_tests/test_oidc_verifier_cache.py: JWKS refresh throttling, key rotation and
 * recovery through the public verifier.
 *
 * @since 2026-12-18
 */
class OidcTokenVerifierTest {
    private static final String ISSUER = "https://sso.example.test/realms/cache-tests";

    private KeyPair key;
    private String kid;
    private double clock;
    private int fetches;
    private int status;
    private Map<String, Object> jwks;
    private final List<String> paths = new ArrayList<>();
    private OidcConnectionConfig options;
    private OidcTokenVerifier verifier;

    @BeforeEach
    void setUp() {
        key = TestJwts.rsaKeyPair();
        kid = "known-key";
        clock = 1000.0;
        fetches = 0;
        status = 200;
        jwks = null;
        options = new OidcConnectionConfig("cache-tests", null, null, null, ISSUER, "web-login", null, null,
                "test-organization", "test-tools", null, null, null, null, null, null);
        verifier = newVerifier(options);
    }

    private OidcTokenVerifier newVerifier(OidcConnectionConfig config) {
        return new OidcTokenVerifier(config, new FakeHttpClient(this::upstream), () -> clock, null);
    }

    private FakeHttpClient.Reply upstream(FakeHttpClient.Exchange exchange) {
        String path = exchange.uri().getPath();
        paths.add(path);
        if (path.endsWith("openid-configuration")) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("issuer", ISSUER);
            metadata.put("authorization_endpoint", ISSUER + "/auth");
            metadata.put("token_endpoint", ISSUER + "/token");
            metadata.put("jwks_uri", ISSUER + "/certs");
            metadata.put("code_challenge_methods_supported", List.of("S256"));
            return new FakeHttpClient.Reply(200, TestJwts.json(metadata));
        }
        assertThat(path).endsWith("/certs");
        fetches++;
        if (status != 200) {
            return new FakeHttpClient.Reply(status, "");
        }
        Map<String, Object> body = jwks;
        if (body == null) {
            body = Map.of("keys", List.of(TestJwts.jwk((RSAPublicKey) key.getPublic(), kid)));
        }
        return new FakeHttpClient.Reply(200, TestJwts.json(body));
    }

    private Map<String, Object> verify(OidcTokenVerifier target, String tokenKid) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("sub", "subject-1");
        claims.put("aud", "test-tools");
        claims.put("azp", "web-login");
        claims.put("iat", now);
        claims.put("exp", now + 300);
        String token = TestJwts.rs256(key.getPrivate(), tokenKid == null ? kid : tokenKid, claims);
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("access_token", token);
        bundle.put("token_type", "Bearer");
        return target.validateAccessToken(bundle, "test-tools");
    }

    private Map<String, Object> verify(String tokenKid) {
        return verify(verifier, tokenKid);
    }

    @Test
    void validateAccessToken_unknownKidBurst_sharesOneRefreshAndKeepsKnownKeys() {
        // Given a warm key cache
        verify(null);

        // When several unknown key ids arrive at once
        List<Throwable> results = new ArrayList<>();
        for (String unknown : List.of("missing", "missing", "new-1", "new-2")) {
            try {
                verify(unknown);
            } catch (FederationError exc) {
                results.add(exc);
            }
        }

        // Then they share one refresh and the known key stays usable without another fetch
        assertThat(results).hasSize(4);
        assertThat(fetches).isEqualTo(2);
        assertThat(verify(null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(2);
    }

    @Test
    void validateAccessToken_rotationAfterNormalCacheLoad_doesNotWaitForCooldown() {
        // Given a normal cache load
        verify(null);

        // When the issuer rotates its key
        key = TestJwts.rsaKeyPair();
        kid = "rotated-key";

        // Then the new key is fetched at once
        assertThat(verify(null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(2);
    }

    @Test
    void validateAccessToken_missCooldownExpires_discoversRotatedKey() {
        // Given a miss that started the cooldown
        verify(null);
        assertThatThrownBy(() -> verify("missing")).isInstanceOf(FederationError.class)
                .hasMessageContaining("access token validation failed");
        key = TestJwts.rsaKeyPair();
        kid = "rotated-key";

        // When the rotated key is used before the cooldown ends
        clock = 1059;

        // Then it is rejected without a fetch, and accepted once the cooldown has passed
        assertThatThrownBy(() -> verify(null)).isInstanceOf(FederationError.class)
                .hasMessageContaining("access token validation failed");
        assertThat(fetches).isEqualTo(2);
        clock = 1060;
        assertThat(verify(null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(3);
    }

    @Test
    void validateAccessToken_expiredCache_refreshesKnownKey() {
        // Given a warm cache
        verify(null);

        // When the cache lifetime passes
        clock += 301;

        // Then the known key is fetched again
        assertThat(verify(null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(2);
    }

    @Test
    void validateAccessToken_failedInitialFetch_isThrottledAndRecovers() {
        // Given a failing JWKS endpoint
        status = 503;

        // When tokens are validated repeatedly
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> verify(null)).isInstanceOf(FederationError.class);
        }

        // Then only one fetch happened, and the endpoint is retried after the cooldown
        assertThat(fetches).isEqualTo(1);
        status = 200;
        clock += 60;
        assertThat(verify(null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(2);
    }

    static Stream<Map<String, Object>> invalidKeySets() {
        return Stream.of(Map.of("keys", "invalid"), Map.of("keys", List.of("invalid")));
    }

    @ParameterizedTest
    @MethodSource("invalidKeySets")
    void validateAccessToken_invalidRefresh_doesNotReplaceCachedKeys(Map<String, Object> invalid) {
        // Given a warm cache
        verify(null);

        // When a refresh returns an invalid key set
        jwks = invalid;
        assertThatThrownBy(() -> verify("missing")).isInstanceOf(FederationError.class)
                .hasMessageContaining("access token validation failed");
        assertThatThrownBy(() -> verify("another-missing")).isInstanceOf(FederationError.class)
                .hasMessageContaining("access token validation failed");

        // Then the cached keys survive
        assertThat(verify(null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(2);
    }

    @Test
    void validateAccessToken_refreshCooldown_isIsolatedBetweenConnections() {
        // Given a connection in cooldown
        verify(null);
        assertThatThrownBy(() -> verify("missing")).isInstanceOf(FederationError.class);

        // When another connection validates a token
        OidcTokenVerifier other = newVerifier(new OidcConnectionConfig("other-connection", options.name(),
                options.flow(), options.surface(), options.issuer(), options.clientId(), options.clientSecret(),
                options.redirectUri(), options.organizationId(), options.accessTokenAudience(), options.scope(),
                options.caBundle(), options.handoffAccessToken(), options.automaticSilentRenew(),
                options.requireExp(), options.claimMapping()));

        // Then it has its own cache and cooldown
        assertThat(verify(other, null)).containsEntry("sub", "subject-1");
        assertThat(fetches).isEqualTo(3);
    }

    @Test
    void identityFromClaims_claimMapping_followsNestedPathsAndDropsNullAttributes() {
        // Given a connection mapping the display name to a nested claim
        OidcConnectionConfig mapped = new OidcConnectionConfig("mapped", null, null, null, ISSUER, "web-login",
                null, null, "org", "tools", null, null, null, null, null,
                Map.of("display_name", "employee.full_name"));
        OidcTokenVerifier target = newVerifier(mapped);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", "subject-1");
        claims.put("preferred_username", "employee-1");
        claims.put("employee", Map.of("full_name", "Employee One"));

        // When the identity is built
        ExternalIdentity identity = target.identityFromClaims(
                new FederationConnection("mapped", ISSUER, "org", "Org"), claims);

        // Then the mapped display name is used and absent attributes are omitted
        assertThat(identity.displayName()).isEqualTo("Employee One");
        assertThat(identity.externalSubject()).isEqualTo("subject-1");
        assertThat(identity.issuer()).isEqualTo(ISSUER);
        assertThat(identity.attributes()).containsOnlyKeys("preferred_username");
    }

    @Test
    void identityFromClaims_invalidGroups_rejected() {
        // Given groups that are not a list of strings
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", "subject-1");
        claims.put("groups", List.of("ok", 1));

        // When / Then
        assertThatThrownBy(() -> verifier.identityFromClaims(
                new FederationConnection("cache-tests", ISSUER, "org", "Org"), claims))
                .isInstanceOf(FederationError.class).hasMessage("OIDC groups claim is invalid");
    }
}
