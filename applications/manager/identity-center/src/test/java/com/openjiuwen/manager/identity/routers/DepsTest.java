/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import com.openjiuwen.manager.identity.App;
import com.openjiuwen.manager.identity.HTTPException;
import com.openjiuwen.manager.identity.core.AuthorizationSessionInvalidError;
import com.openjiuwen.manager.identity.core.AuthorizationUnavailableError;
import com.openjiuwen.manager.identity.core.DirectoryAuthorizationClient;
import com.openjiuwen.manager.identity.core.auth.AuthTestFixture;

/**
 * Tests for {@link Deps} (port of identity_center/routers/deps.py). Ports the guard logic checked by
 * tests/system_tests/test_directory_authorization_http.py at the dependency level: an ordinary manager session
 * cannot manage the directory, role removal applies to the existing session, a disabled account is rejected
 * before the authorization query, and an authorization outage only affects directory management. The HTTP-level
 * port of that system test is {@code IamRoutersTest}.
 *
 * @since 2026-12-18
 */
class DepsTest {
    @TempDir
    static Path tmp;

    /** Read-only user table shared by all tests (hashing and key generation are slow). */
    private static AuthTestFixture fx;

    private Deps deps;
    private final List<String> calls = new ArrayList<>();
    private final Map<String, Boolean> decisions = new HashMap<>();
    private RuntimeException outage;

    @BeforeAll
    static void openFixture() {
        fx = AuthTestFixture.open(tmp);
        fx.createLocalUser("admin", "pw", "active", true);
        fx.createLocalUser("user1", "pw", "active", false);
        fx.createLocalUser("off", "pw", "disabled", false);
    }

    @AfterAll
    static void closeFixture() {
        fx.close();
    }

    @BeforeEach
    void setUp() {
        decisions.put("admin", true);
        decisions.put("user1", false);
        DirectoryAuthorizationClient authorizer = mock(DirectoryAuthorizationClient.class);
        when(authorizer.isDirectoryAdmin(anyString(), anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            String userId = invocation.getArgument(1);
            assertThat(fx.tokens().decodeAccessToken(token).get("sub")).isEqualTo(userId);
            calls.add(userId);
            if (outage != null) {
                throw outage;
            }
            return decisions.getOrDefault(userId, false);
        });
        App app = mock(App.class);
        when(app.directoryAuthorizer()).thenReturn(authorizer);
        deps = new Deps(fx.tokens(), fx.authService(), app);
    }

    @Test
    void oauth2Scheme_missingHeader_returns401NotAuthenticated() {
        // Given: no Authorization header
        MockHttpServletRequest request = new MockHttpServletRequest();

        // When / Then: FastAPI OAuth2PasswordBearer
        assertThatThrownBy(() -> Deps.oauth2Scheme(request)).isInstanceOfSatisfying(HTTPException.class, exc -> {
            assertThat(exc.statusCode()).isEqualTo(401);
            assertThat(exc.detail()).isEqualTo("Not authenticated");
            assertThat(exc.getHeaders().getFirst("WWW-Authenticate")).isEqualTo("Bearer");
        });
    }

    @Test
    void oauth2Scheme_otherScheme_returns401() {
        // Given
        MockHttpServletRequest request = withAuthorization("Basic abc");

        // When / Then
        assertThatThrownBy(() -> Deps.oauth2Scheme(request)).satisfies(status(401));
    }

    @Test
    void oauth2Scheme_bearerAnyCase_returnsStrippedToken() {
        // Given / When / Then: scheme compared case-insensitively, the parameter stripped
        assertThat(Deps.oauth2Scheme(withAuthorization("bEaReR   tok-1  "))).isEqualTo("tok-1");
        assertThat(Deps.oauth2Scheme(withAuthorization("Bearer"))).isEmpty();
    }

    @Test
    void loginSurface_noIngressHeader_returnsRequested() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest();

        // When / Then
        assertThat(Deps.loginSurface(request, "user")).isEqualTo("user");
        assertThat(Deps.loginSurface(request)).isNull();
    }

    @Test
    void loginSurface_ingressHeader_overridesAndMustMatch() {
        // Given: the web entry point overwrote the surface header
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(Deps.WEB_SURFACE_HEADER, "manager");

        // When / Then
        assertThat(Deps.loginSurface(request)).isEqualTo("manager");
        assertThat(Deps.loginSurface(request, "manager")).isEqualTo("manager");
        assertThatThrownBy(() -> Deps.loginSurface(request, "user")).isInstanceOfSatisfying(HTTPException.class,
                exc -> {
                    assertThat(exc.statusCode()).isEqualTo(403);
                    assertThat(exc.detail()).isEqualTo("login surface mismatch");
                });
    }

    @Test
    void loginSurface_invalidIngressHeader_returns403() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(Deps.WEB_SURFACE_HEADER, "admin");

        // When / Then
        assertThatThrownBy(() -> Deps.loginSurface(request)).satisfies(status(403));
    }

    @Test
    void getCurrentClaims_invalidToken_returns401InvalidOrExpired() {
        // Given
        MockHttpServletRequest request = withAuthorization("Bearer not-a-jwt");

        // When / Then
        assertThatThrownBy(() -> deps.getCurrentClaims(request)).isInstanceOfSatisfying(HTTPException.class,
                exc -> {
                    assertThat(exc.statusCode()).isEqualTo(401);
                    assertThat(exc.detail()).isEqualTo("invalid or expired token");
                    assertThat(exc.getHeaders().getFirst("WWW-Authenticate")).isEqualTo("Bearer");
                });
    }

    @Test
    void getCurrentClaims_tokenWithoutKnownSurface_returns401() {
        // Given: a validly signed token whose surface is not manager/user
        MockHttpServletRequest request = bearer(token("user1", "admin"));

        // When / Then
        assertThatThrownBy(() -> deps.getCurrentClaims(request)).satisfies(status(401));
    }

    @Test
    void getCurrentClaims_surfaceDiffersFromIngress_returns403() {
        // Given: a manager token presented through the user entry point
        MockHttpServletRequest request = bearer(token("user1", "manager"));
        request.addHeader(Deps.WEB_SURFACE_HEADER, "user");

        // When / Then
        assertThatThrownBy(() -> deps.getCurrentClaims(request)).satisfies(status(403));
    }

    @Test
    void getCurrentClaims_validToken_returnsClaimsCachedPerRequest() {
        // Given
        MockHttpServletRequest request = bearer(token("user1", "user"));

        // When
        Map<String, Object> claims = deps.getCurrentClaims(request);

        // Then
        assertThat(claims.get("sub")).isEqualTo("user1");
        assertThat(claims.get("surface")).isEqualTo("user");
        assertThat(deps.getCurrentClaims(request)).isSameAs(claims);
    }

    @Test
    void requireAdmin_ordinaryManagerSession_returns403AfterOneQuery() {
        // Given: user1 holds a manager session but is not a platform admin
        MockHttpServletRequest request = bearer(token("user1", "manager"));

        // When / Then
        assertThatThrownBy(() -> deps.requireAdmin(request)).isInstanceOfSatisfying(HTTPException.class, exc -> {
            assertThat(exc.statusCode()).isEqualTo(403);
            assertThat(exc.detail()).isEqualTo("admin required");
        });
        assertThat(calls).containsExactly("user1");
    }

    @Test
    void requireAdmin_administrator_returnsClaims() {
        // Given
        MockHttpServletRequest request = bearer(token("admin", "manager"));

        // When
        Map<String, Object> claims = deps.requireAdmin(request);

        // Then: cached for the request (FastAPI dependency cache)
        assertThat(claims.get("sub")).isEqualTo("admin");
        assertThat(deps.requireAdmin(request)).isSameAs(claims);
        assertThat(calls).containsExactly("admin");
    }

    @Test
    void requireAdmin_roleRemoval_appliesToTheExistingSession() {
        // Given: one session token of user1
        String token = token("user1", "manager");
        decisions.put("user1", true);

        // When: the role is granted, then removed between two requests
        Map<String, Object> claims = deps.requireAdmin(bearer(token));
        decisions.put("user1", false);

        // Then: the second request is denied with the same token
        assertThat(claims.get("sub")).isEqualTo("user1");
        assertThatThrownBy(() -> deps.requireAdmin(bearer(token))).satisfies(status(403));
        assertThat(calls).containsExactly("user1", "user1");
    }

    @Test
    void requireAdmin_disabledAccount_isRejectedBeforeTheAuthorizationQuery() {
        // Given: a still-valid manager token of a disabled account
        MockHttpServletRequest request = bearer(token("off", "manager"));

        // When / Then
        assertThatThrownBy(() -> deps.requireAdmin(request)).isInstanceOfSatisfying(HTTPException.class, exc -> {
            assertThat(exc.statusCode()).isEqualTo(401);
            assertThat(exc.detail()).isEqualTo("invalid or expired token");
        });
        assertThat(calls).isEmpty();
    }

    @Test
    void requireAdmin_unknownUser_returns401WithoutQuery() {
        // Given
        MockHttpServletRequest request = bearer(token("ghost", "manager"));

        // When / Then
        assertThatThrownBy(() -> deps.requireAdmin(request)).satisfies(status(401));
        assertThat(calls).isEmpty();
    }

    @Test
    void requireAdmin_userSurfaceSession_returns403WithoutQuery() {
        // Given: an end-user session, even of the administrator
        MockHttpServletRequest request = bearer(token("admin", "user"));

        // When / Then
        assertThatThrownBy(() -> deps.requireAdmin(request)).satisfies(status(403));
        assertThat(calls).isEmpty();
    }

    @Test
    void requireAdmin_authorizationOutage_returns503() {
        // Given: the authorization service is unavailable
        outage = new AuthorizationUnavailableError("authorization query failed");
        MockHttpServletRequest request = bearer(token("admin", "manager"));

        // When / Then
        assertThatThrownBy(() -> deps.requireAdmin(request)).isInstanceOfSatisfying(HTTPException.class, exc -> {
            assertThat(exc.statusCode()).isEqualTo(503);
            assertThat(exc.detail()).isEqualTo("authorization service unavailable");
        });
        assertThat(calls).containsExactly("admin");
    }

    @Test
    void requireAdmin_authorizationOutage_doesNotAffectUserIdentity() {
        // Given: an outage and an end-user session
        outage = new AuthorizationUnavailableError("authorization query failed");
        MockHttpServletRequest request = bearer(token("user1", "user"));

        // When: the identity dependency resolves without any authorization query
        Map<String, Object> claims = deps.getCurrentClaims(request);

        // Then: only directory management is refused (403, still without a query)
        assertThat(claims.get("sub")).isEqualTo("user1");
        assertThatThrownBy(() -> deps.requireAdmin(bearer(token("user1", "user"))))
                .satisfies(status(403));
        assertThat(calls).isEmpty();
    }

    @Test
    void requireAdmin_sessionRejectedByAuthorizationService_returns401() {
        // Given
        outage = new AuthorizationSessionInvalidError("login session rejected");
        MockHttpServletRequest request = bearer(token("admin", "manager"));

        // When / Then
        assertThatThrownBy(() -> deps.requireAdmin(request)).isInstanceOfSatisfying(HTTPException.class, exc -> {
            assertThat(exc.statusCode()).isEqualTo(401);
            assertThat(exc.getHeaders().getFirst("WWW-Authenticate")).isEqualTo("Bearer");
        });
    }

    private static Consumer<Throwable> status(int expected) {
        return exc -> assertThat(exc).isInstanceOfSatisfying(HTTPException.class,
                http -> assertThat(http.statusCode()).isEqualTo(expected));
    }

    private String token(String userId, String surface) {
        return fx.tokens().issueAccessToken(userId, userId, false, List.of(), surface).accessToken();
    }

    private static MockHttpServletRequest bearer(String token) {
        return withAuthorization("Bearer " + token);
    }

    private static MockHttpServletRequest withAuthorization(String value) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", value);
        return request;
    }
}
