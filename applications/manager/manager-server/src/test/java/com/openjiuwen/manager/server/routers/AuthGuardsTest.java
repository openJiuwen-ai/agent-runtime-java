/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.util.Base64URL;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.manager.server.security.JwtVerify;
import com.openjiuwen.manager.server.security.PublicKeyUnavailableError;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of the token and role-boundary cases of manager_server/tests/unit_tests/test_management_authentication.py
 * against {@link AuthGuards} with a real signed RS256 JWT, the real {@link JwtVerify} (public key served by a
 * local fake identity endpoint) and a real SQLite authorization database.
 *
 * @since 2026-12-18
 */
class AuthGuardsTest {
    private static KeyPair signingKey;

    @TempDir
    Path dir;

    private HttpServer identity;

    private final AtomicReference<byte[]> servedPem = new AtomicReference<>();

    private final AtomicInteger fetches = new AtomicInteger();

    private DbHandler handler;

    private AuthGuards guards;

    @BeforeAll
    static void keys() {
        signingKey = AuthTestSupport.rsaKey();
    }

    @BeforeEach
    void setUp() throws IOException {
        servedPem.set(AuthTestSupport.publicPem(signingKey));
        identity = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        identity.createContext("/v1/auth/public_key", exchange -> {
            fetches.incrementAndGet();
            byte[] body = servedPem.get();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        identity.start();
        Settings settings = Settings.of(Map.of("IDENTITY_PUBLIC_KEY_URL",
            "http://127.0.0.1:" + identity.getAddress().getPort() + "/v1/auth/public_key"));
        handler = AuthTestSupport.database(dir);
        guards = new AuthGuards(new JwtVerify(settings), handler);
    }

    @AfterEach
    void tearDown() {
        identity.stop(0);
        handler.disconnect();
    }

    private static String token(String subject, Map<String, Object> changes) {
        Map<String, Object> claims = AuthTestSupport.claims(subject);
        claims.putAll(changes);
        return AuthTestSupport.sign(signingKey, claims);
    }

    private static void assertUnauthorized(ThrowingCallable call) {
        assertThatThrownBy(call)
            .isInstanceOfSatisfying(HttpException.class, exc -> {
                assertThat(exc.statusCode()).isEqualTo(401);
                assertThat(exc.detail()).isEqualTo("unauthorized");
                assertThat(exc.headers()).containsExactly(Map.entry("WWW-Authenticate", "Bearer"));
            });
    }

    private static void assertForbidden(ThrowingCallable call, String detail) {
        assertThatThrownBy(call)
            .isInstanceOfSatisfying(HttpException.class, exc -> {
                assertThat(exc.statusCode()).isEqualTo(403);
                assertThat(exc.detail()).isEqualTo(detail);
                assertThat(exc.headers()).isEmpty();
            });
    }

    // ------------------------------------------------------------------ get_current_user

    @ParameterizedTest
    @ValueSource(strings = {"", "Bearer", "Bearer   ", "Basic abc", "bearer-token", "Bearer invalid"})
    void getCurrentUser_missingOrInvalidBearer_unauthorized(String header) {
        // Given / When / Then
        assertUnauthorized(() -> guards.getCurrentUser(header));
        assertUnauthorized(() -> guards.getCurrentUser(null));
    }

    @Test
    void getCurrentUser_validToken_buildsPrincipalFromClaims() {
        // Given
        String token = token("alice", Map.of("groups", List.of("g1", "g2"), "name", "Alice", "is_admin", true));

        // When
        CurrentUser user = guards.getCurrentUser("BEARER  " + token + " ");

        // Then
        assertThat(user).isEqualTo(new CurrentUser("manager", "alice", false, List.of("g1", "g2"), "Alice"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"exp", "iat", "sub", "iss", "aud", "typ"})
    void getCurrentUser_requiredClaimMissing_unauthorized(String claim) {
        // Given
        Map<String, Object> claims = AuthTestSupport.claims("regular");
        claims.remove(claim);
        String token = AuthTestSupport.sign(signingKey, claims);

        // When / Then
        assertUnauthorized(() -> guards.getCurrentUser("Bearer " + token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "other"})
    void getCurrentUser_surfaceMissingOrUnknown_loginRequired(String surface) {
        // Given
        Map<String, Object> claims = AuthTestSupport.claims("regular");
        if (surface.isEmpty()) {
            claims.remove("surface");
        } else {
            claims.put("surface", surface);
        }
        String token = AuthTestSupport.sign(signingKey, claims);

        // When / Then
        assertThatThrownBy(() -> guards.getCurrentUser("Bearer " + token))
            .isInstanceOfSatisfying(HttpException.class, exc -> {
                assertThat(exc.statusCode()).isEqualTo(401);
                assertThat(exc.detail()).isEqualTo("login required");
                assertThat(exc.headers()).isEmpty();
            });
    }

    static Stream<Arguments> invalidClaims() {
        long now = System.currentTimeMillis() / 1000;
        return Stream.of(
            Arguments.of("exp", 1),
            Arguments.of("iat", now + 86400),
            Arguments.of("iss", "wrong"),
            Arguments.of("aud", "wrong"),
            Arguments.of("sub", ""),
            Arguments.of("sub", "  "),
            Arguments.of("sub", 1),
            Arguments.of("typ", "refresh"),
            Arguments.of("groups", "admin"),
            Arguments.of("groups", List.of(1)),
            Arguments.of("exp", null),
            Arguments.of("iat", List.of()),
            Arguments.of("exp", true),
            Arguments.of("exp", "12345678900"));
    }

    @ParameterizedTest
    @MethodSource("invalidClaims")
    void getCurrentUser_invalidClaim_unauthorized(String claim, Object value) {
        // Given
        Map<String, Object> claims = AuthTestSupport.claims("regular");
        claims.put(claim, value);
        String token = AuthTestSupport.sign(signingKey, claims);

        // When / Then
        assertUnauthorized(() -> guards.getCurrentUser("Bearer " + token));
    }

    @Test
    void getCurrentUser_rotatedSigningKey_refetchesPublicKeyOnce() {
        // Given: the cached key is the old one, the identity service now publishes a rotated key
        guards.getCurrentUser("Bearer " + token("regular", Map.of()));
        KeyPair rotated = AuthTestSupport.rsaKey();
        servedPem.set(AuthTestSupport.publicPem(rotated));
        String token = AuthTestSupport.sign(rotated, AuthTestSupport.claims("regular"));

        // When
        CurrentUser user = guards.getCurrentUser("Bearer " + token);

        // Then
        assertThat(user.userId()).isEqualTo("regular");
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    void getCurrentUser_publicKeyOutage_serviceUnavailable() {
        // Given
        JwtVerify jwtVerify = mock(JwtVerify.class);
        when(jwtVerify.decodeToken(anyString()))
            .thenThrow(new PublicKeyUnavailableError("test outage", new IOException("down")));
        AuthGuards outage = new AuthGuards(jwtVerify, handler);

        // When / Then
        assertThatThrownBy(() -> outage.getCurrentUser("Bearer x"))
            .isInstanceOfSatisfying(HttpException.class, exc -> {
                assertThat(exc.statusCode()).isEqualTo(503);
                assertThat(exc.detail()).isEqualTo("authentication service unavailable");
                assertThat(exc.headers()).isEmpty();
            });
    }

    @Test
    void getCurrentUser_forgedSignatureOrWrongAlgorithm_unauthorized() throws JOSEException {
        // Given
        Map<String, Object> claims = AuthTestSupport.claims("admin");
        String otherKey = AuthTestSupport.sign(AuthTestSupport.rsaKey(), claims);
        JWSObject hmac = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 7);
        hmac.sign(new MACSigner(secret));
        String none = Base64URL.encode("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + new Payload(claims).toBase64URL() + ".";

        // When / Then
        for (String invalid : List.of(otherKey, hmac.serialize(), none)) {
            assertUnauthorized(() -> guards.getCurrentUser("Bearer " + invalid));
        }
    }

    // ------------------------------------------------------------------ surfaces / admin / permissions

    @Test
    void requireSurface_wrongSurface_forbidden() {
        // Given
        CurrentUser manager = new CurrentUser("manager", "admin", false, List.of(), null);
        CurrentUser user = new CurrentUser("user", "admin", false, List.of(), null);

        // When / Then
        assertThat(guards.requireManagerSurface(manager)).isSameAs(manager);
        assertThat(guards.requireUserSurface(user)).isSameAs(user);
        assertForbidden(() -> guards.requireManagerSurface(user), "manager session required");
        assertForbidden(() -> guards.requireUserSurface(manager), "user session required");
    }

    @Test
    void requireAdmin_localRolesNotIdentityAdmin_boundaries() {
        // Given: the identity is_admin claim is ignored; only Manager-local roles count
        CurrentUser seededAdmin = guards.getCurrentUser("Bearer " + token("admin", Map.of()));
        CurrentUser regular = guards.getCurrentUser("Bearer " + token("regular", Map.of("is_admin", true)));
        AuthzService service = new AuthzService(handler);

        // When / Then: no role at all
        assertThat(guards.requireAdmin(seededAdmin)).isSameAs(seededAdmin);
        assertForbidden(() -> guards.requireAdmin(regular), "admin required");
        assertForbidden(() -> guards.requireAdmin(new CurrentUser("manager", "", false, List.of(), null)),
            "admin required");

        // When / Then: an enabled admin-scope role allows legacy APIs but not finer permissions
        service.createRole(new AuthzService.RoleCreateParams("reader", "Reader", null, "admin",
            List.of("quota:read"), "admin"));
        service.assignRoleUsers("reader", List.of("regular"), "admin", null);
        assertThat(guards.requireAdmin(regular)).isSameAs(regular);
        assertThat(guards.requirePermission(regular, "quota:read")).isSameAs(regular);
        assertForbidden(() -> guards.requirePermission(regular, "quota:write"), "permission required: quota:write");
        assertForbidden(() -> guards.requirePermission(regular, "iam:role:read"),
            "permission required: iam:role:read");

        // When / Then: disabled role
        service.updateRole("reader", new AuthzService.RoleUpdateParams(null, null, null, false, null, "admin"));
        assertForbidden(() -> guards.requireAdmin(regular), "admin required");

        // When / Then: re-enabled but the assignment expired
        service.updateRole("reader", new AuthzService.RoleUpdateParams(null, null, null, true, null, "admin"));
        assertThat(guards.requireAdmin(regular)).isSameAs(regular);
        handler.update(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
            Map.of("role_id", "reader", "user_id", "regular"),
            Map.of("expires_at", Utils.utcNow().minusSeconds(1)));
        assertForbidden(() -> guards.requireAdmin(regular), "admin required");

        // When / Then: role users replaced by nobody
        service.replaceRoleUsers("reader", List.of(), "admin");
        assertForbidden(() -> guards.requireAdmin(regular), "admin required");
    }

    @Test
    void hasPermission_emptyUserId_false() {
        // Given / When / Then
        assertThat(guards.hasPermission(new CurrentUser("manager", "", false, null, null), "quota:read")).isFalse();
        assertThat(new CurrentUser("manager", "x", false, null, null).groups()).isEmpty();
    }
}
