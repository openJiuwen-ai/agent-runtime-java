/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.manager.identity.models.IdentityModels;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link IdentityAuthService} and {@link LocalPasswordProvider} (port of
 * identity_center/core/auth/service.py and providers.py). Covers the login / refresh / logout behaviour that the
 * Python system tests (test_directory_authorization_http.py, test_federation_http_flow.py) exercise through
 * HTTP: surface-bound refresh tokens, rotation, and the user's organizations.
 *
 * @since 2026-12-18
 */
class IdentityAuthServiceTest {
    private static final int REFRESH_TTL = 600;

    @TempDir
    Path tmp;

    private AuthTestFixture fx;
    private IdentityAuthService service;

    @BeforeEach
    void setUp() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("IDENTITY_SEED_ADMIN", "false");
        env.put("IDENTITY_SEED_USER1", "false");
        env.put("IDENTITY_REFRESH_TTL", Integer.toString(REFRESH_TTL));
        fx = AuthTestFixture.open(tmp, env);
        service = fx.authService();
        fx.createLocalUser("alice", "alice-pw", "active", true);
        fx.createLocalUser("bob", "bob-pw", "disabled", false);
    }

    @AfterEach
    void tearDown() {
        fx.close();
    }

    @Test
    void login_validCredentials_issuesBundleAndStoresSurfaceBoundSession() {
        // Given: alice belongs to one real organization and to the reserved "no organization" row
        fx.createOrg("g1", "Group 1", "active");
        fx.addMembership("alice", "g1");
        fx.addMembership("alice", IdentityModels.NO_ORG_GROUP_ID);

        // When: alice logs in on the user surface
        AuthResult result = service.login("alice", "alice-pw", "user");

        // Then: the bundle has the Python keys, and the access token carries surface and real groups only
        assertThat(result.isError()).isFalse();
        Map<String, Object> bundle = result.bundle();
        assertThat(bundle).containsOnlyKeys("access_token", "token_type", "expires_in", "refresh_token", "user");
        assertThat(bundle).containsEntry("token_type", "bearer").containsEntry("expires_in", 1800);
        assertThat(bundle.get("user")).isEqualTo(Map.of(
                "user_id", "alice", "display_name", "Name alice", "is_admin", true, "status", "active"));
        Map<String, Object> claims = fx.tokens().decodeAccessToken((String) bundle.get("access_token"));
        assertThat(claims).containsEntry("sub", "alice").containsEntry("surface", "user")
                .containsEntry("groups", List.of("g1"));
        Map<String, Object> session = fx.handler()
                .get("auth_session", Map.of("refresh_token", bundle.get("refresh_token"))).orElseThrow();
        assertThat(session).containsEntry("user_id", "alice");
        assertThat(session.get("data")).isEqualTo(Map.of("surface", "user"));
        LocalDateTime expected = LocalDateTime.ofInstant(AuthTestFixture.START, ZoneOffset.UTC)
                .plusSeconds(REFRESH_TTL);
        assertThat(session.get("expires_at")).isEqualTo(expected);
        assertThat((String) bundle.get("refresh_token")).matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    void login_usernameWithPythonWhitespace_isStripped() {
        // Given: a user name padded with spaces, a tab and a no-break space (Python str.strip removes all)
        String padded = " \t\u00a0alice\u00a0 ";

        // When
        AuthResult result = service.login(padded, "alice-pw", "manager");

        // Then
        assertThat(result.isError()).isFalse();
    }

    @Test
    void login_wrongPasswordOrUnknownUserOrProvider_badCredentials() {
        // Given: alice exists
        // When / Then: every failure maps to the same code
        assertThat(service.login("alice", "wrong", "manager").error()).isEqualTo("bad_credentials");
        assertThat(service.login("nobody", "alice-pw", "manager").error()).isEqualTo("bad_credentials");
        assertThat(service.login("alice", "alice-pw", "no-such-provider", "manager").error())
                .isEqualTo("bad_credentials");
        assertThat(fx.handler().listRecords("auth_session", Map.of(), 10, 0)).isEmpty();
    }

    @Test
    void login_identityWithoutUserRow_badCredentials() {
        // Given: an auth identity whose user row is gone
        fx.handler().delete("identity_user", Map.of("user_id", "alice"));

        // When / Then
        assertThat(service.login("alice", "alice-pw", "manager").error()).isEqualTo("bad_credentials");
    }

    @Test
    void login_disabledUser_disabled() {
        // Given: bob is disabled
        // When / Then
        assertThat(service.login("bob", "bob-pw", "manager").error()).isEqualTo("disabled");
    }

    @Test
    void issueForUserId_activeUnknownDisabled_mapsLikeLogin() {
        // Given: alice active, bob disabled
        // When / Then
        assertThat(service.issueForUserId("alice", "user").isError()).isFalse();
        assertThat(service.issueForUserId("ghost", "user").error()).isEqualTo("bad_credentials");
        assertThat(service.issueForUserId("bob", "user").error()).isEqualTo("disabled");
    }

    @Test
    void refresh_validToken_rotatesAndKeepsBoundSurface() {
        // Given: a user-surface login
        String oldRefresh = (String) service.login("alice", "alice-pw", "user").bundle().get("refresh_token");

        // When: it is refreshed without a requested surface
        AuthResult rotated = service.refresh(oldRefresh, null);

        // Then: a new bundle on the bound surface; the old refresh token is revoked
        assertThat(rotated.isError()).isFalse();
        assertThat(rotated.bundle().get("refresh_token")).isNotEqualTo(oldRefresh);
        Map<String, Object> claims = fx.tokens().decodeAccessToken((String) rotated.bundle().get("access_token"));
        assertThat(claims).containsEntry("surface", "user");
        assertThat(fx.handler().get("auth_session", Map.of("refresh_token", oldRefresh))).isEmpty();
        assertThat(service.refresh(oldRefresh, null).error()).isEqualTo("invalid_refresh");
    }

    @Test
    void refresh_surfaceMismatch_invalidWithoutRevoking() {
        // Given: a user-surface refresh token
        String refresh = (String) service.login("alice", "alice-pw", "user").bundle().get("refresh_token");

        // When: a manager refresh is requested
        AuthResult result = service.refresh(refresh, "manager");

        // Then: rejected, but the session stays (Python returns before deleting)
        assertThat(result.error()).isEqualTo("invalid_refresh");
        assertThat(fx.handler().get("auth_session", Map.of("refresh_token", refresh))).isPresent();
        assertThat(service.refresh(refresh, "user").isError()).isFalse();
    }

    @Test
    void refresh_expiredToken_invalidAndRevoked() {
        // Given: a refresh token whose lifetime has passed
        String refresh = (String) service.login("alice", "alice-pw", "manager").bundle().get("refresh_token");
        fx.clock().advance(Duration.ofSeconds(REFRESH_TTL + 1L));

        // When
        AuthResult result = service.refresh(refresh, null);

        // Then
        assertThat(result.error()).isEqualTo("invalid_refresh");
        assertThat(fx.handler().get("auth_session", Map.of("refresh_token", refresh))).isEmpty();
    }

    @Test
    void refresh_exactlyAtExpiry_stillValid() {
        // Given: the clock sits exactly on expires_at (Python compares with ">")
        String refresh = (String) service.login("alice", "alice-pw", "manager").bundle().get("refresh_token");
        fx.clock().advance(Duration.ofSeconds(REFRESH_TTL));

        // When / Then
        assertThat(service.refresh(refresh, "manager").isError()).isFalse();
    }

    @Test
    void refresh_userDisabledAfterLogin_invalidAndRevoked() {
        // Given: alice logged in, then got disabled
        String refresh = (String) service.login("alice", "alice-pw", "manager").bundle().get("refresh_token");
        fx.handler().update("identity_user", Map.of("user_id", "alice"), Map.of("status", "disabled"));

        // When
        AuthResult result = service.refresh(refresh, null);

        // Then
        assertThat(result.error()).isEqualTo("invalid_refresh");
        assertThat(fx.handler().get("auth_session", Map.of("refresh_token", refresh))).isEmpty();
    }

    @Test
    void refresh_emptyUnknownOrUnboundSession_invalid() {
        // Given: a stored session without a bound surface (legacy data)
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("refresh_token", "legacy-token");
        legacy.put("user_id", "alice");
        legacy.put("data", Map.of("surface", "admin"));
        legacy.put("expires_at", fx.clock().instant().plusSeconds(60));
        legacy.put("created_at", fx.clock().instant());
        legacy.put("updated_at", fx.clock().instant());
        fx.handler().create("auth_session", legacy);

        // When / Then
        assertThat(service.refresh("", null).error()).isEqualTo("invalid_refresh");
        assertThat(service.refresh(null, null).error()).isEqualTo("invalid_refresh");
        assertThat(service.refresh("unknown", null).error()).isEqualTo("invalid_refresh");
        assertThat(service.refresh("legacy-token", null).error()).isEqualTo("invalid_refresh");
    }

    @Test
    void logout_refreshToken_revokesSession() {
        // Given: a login
        String refresh = (String) service.login("alice", "alice-pw", "manager").bundle().get("refresh_token");

        // When
        service.logout(refresh);
        service.logout("");

        // Then
        assertThat(service.refresh(refresh, null).error()).isEqualTo("invalid_refresh");
    }

    @Test
    void listMyOrgs_realActiveOrgs_omitNoOrgEntry() {
        // Given: alice in an active and a disabled organization; the reserved row exists
        fx.createOrg(IdentityModels.NO_ORG_GROUP_ID, "\u65e0\u7ec4\u7ec7", "active");
        fx.createOrg("g1", "Group 1", "active");
        fx.createOrg("g2", "Group 2", "disabled");
        fx.addMembership("alice", "g1");
        fx.addMembership("alice", "g2");

        // When / Then: only the active real organization
        assertThat(service.listMyOrgs("alice"))
                .containsExactly(Map.of("group_id", "g1", "display_name", "Group 1"));
    }

    @Test
    void listMyOrgs_noActiveRealOrg_fallsBackToNoOrgEntry() {
        // Given: alice only in a disabled organization; the reserved row exists
        fx.createOrg(IdentityModels.NO_ORG_GROUP_ID, "\u65e0\u7ec4\u7ec7", "active");
        fx.createOrg("g2", "Group 2", "disabled");
        fx.addMembership("alice", "g2");

        // When / Then
        assertThat(service.listMyOrgs("alice")).containsExactly(
                Map.of("group_id", IdentityModels.NO_ORG_GROUP_ID, "display_name", "\u65e0\u7ec4\u7ec7"));
        assertThat(service.listMyOrgs("bob")).hasSize(1);
    }

    @Test
    void listMyOrgs_noReservedRow_empty() {
        // Given: no organizations at all
        // When / Then
        assertThat(service.listMyOrgs("alice")).isEmpty();
    }

    @Test
    void pyStrip_pythonWhitespace_removed() {
        // Given / When / Then: NEL and no-break space are whitespace for Python str.strip()
        assertThat(IdentityAuthService.pyStrip("\u0085\u00a0 a b \u2003\u001f")).isEqualTo("a b");
        assertThat(IdentityAuthService.pyStrip("   ")).isEmpty();
    }
}
