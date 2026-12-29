/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.IdentityModels;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link Service} seeding (port of identity_center/tests/unit_tests/test_seed_defaults.py: bootstrap
 * passwords come from Identity Center configuration).
 *
 * @since 2026-12-18
 */
class ServiceTest {
    private static final String ADMIN_PASSWORD = "admin-custom&\"password";
    private static final String USER1_PASSWORD = "user1-custom: # password";

    @TempDir
    Path tmp;

    private static Map<String, String> env(boolean seedAdmin, boolean seedUser1, String admin, String user1) {
        Map<String, String> env = new HashMap<>();
        env.put("IDENTITY_SEED_ADMIN", Boolean.toString(seedAdmin));
        env.put("IDENTITY_SEED_USER1", Boolean.toString(seedUser1));
        if (admin != null) {
            env.put("IDENTITY_ADMIN_PASSWORD", admin);
        }
        if (user1 != null) {
            env.put("IDENTITY_USER1_PASSWORD", user1);
        }
        return env;
    }

    @Test
    void seedDefaults_configuredPasswords_seedUsersAndNeverResetExisting() {
        try (AuthTestFixture fx = AuthTestFixture.open(tmp)) {
            // Given: seeding of admin and user1 with configured passwords
            Service first = new Service(Settings.of(env(true, true, ADMIN_PASSWORD, USER1_PASSWORD)), fx.clock());

            // When: the defaults are seeded
            first.seedDefaults(fx.handler());

            // Then: both users exist with the configured (hashed) passwords
            Map<String, Object> admin = fx.handler().get("identity_user", Map.of("user_id", "admin")).orElseThrow();
            Map<String, Object> user1 = fx.handler().get("identity_user", Map.of("user_id", "user1")).orElseThrow();
            Map<String, Object> adminIdentity =
                    fx.handler().listRecords("auth_identity", Map.of("user_id", "admin"), 1, 0).get(0);
            Map<String, Object> user1Identity =
                    fx.handler().listRecords("auth_identity", Map.of("user_id", "user1"), 1, 0).get(0);
            assertThat(Service.truthy(admin.get("is_admin"))).isTrue();
            assertThat(Service.truthy(user1.get("is_admin"))).isFalse();
            assertThat(Password.verifyPassword(ADMIN_PASSWORD, (String) adminIdentity.get("credential"))).isTrue();
            assertThat(Password.verifyPassword(USER1_PASSWORD, (String) user1Identity.get("credential"))).isTrue();
            assertThat(adminIdentity.get("credential")).isNotEqualTo(ADMIN_PASSWORD);

            // When: seeding runs again with changed passwords
            Service second = new Service(Settings.of(env(true, true, "changed", "changed")), fx.clock());
            second.seedDefaults(fx.handler());

            // Then: existing users are not reset
            List<Map<String, Object>> identities = fx.handler().listRecords("auth_identity", Map.of(), 10, 0);
            assertThat(identities).hasSize(2);
            Map<String, String> credentials = new HashMap<>();
            identities.forEach(row -> credentials.put((String) row.get("user_id"), (String) row.get("credential")));
            assertThat(Password.verifyPassword(ADMIN_PASSWORD, credentials.get("admin"))).isTrue();
            assertThat(Password.verifyPassword(USER1_PASSWORD, credentials.get("user1"))).isTrue();
            assertThat(Password.verifyPassword("changed", credentials.get("admin"))).isFalse();
            assertThat(Password.verifyPassword("changed", credentials.get("user1"))).isFalse();
        }
    }

    @Test
    void seedDefaults_missingPassword_cannotCreateUser() {
        try (AuthTestFixture fx = AuthTestFixture.open(tmp)) {
            // Given: admin seeding enabled without a password
            Service service = new Service(Settings.of(env(true, false, null, null)), fx.clock());

            // When / Then: seeding fails naming the variable, and no admin row is created
            assertThatThrownBy(() -> service.seedDefaults(fx.handler()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("IDENTITY_ADMIN_PASSWORD")
                    .hasMessage("Set IDENTITY_ADMIN_PASSWORD before seeding admin");
            assertThat(fx.handler().get("identity_user", Map.of("user_id", "admin"))).isEmpty();
        }
    }

    @Test
    void seedDefaults_seedingDisabled_onlyCreatesNoOrgRowOnce() {
        try (AuthTestFixture fx = AuthTestFixture.open(tmp)) {
            // Given: seeding of both users disabled
            Service service = new Service(Settings.of(env(false, false, null, null)), fx.clock());

            // When: seeding runs twice
            service.seedDefaults(fx.handler());
            service.seedDefaults(fx.handler());

            // Then: only the reserved "no organization" row exists, with the Python display name
            Optional<Map<String, Object>> org =
                    fx.handler().get("identity_org", Map.of("group_id", IdentityModels.NO_ORG_GROUP_ID));
            assertThat(org).isPresent();
            assertThat(org.get()).containsEntry("display_name", "\u65e0\u7ec4\u7ec7").containsEntry("status", "active");
            assertThat(fx.handler().listRecords("identity_org", Map.of(), 10, 0)).hasSize(1);
            assertThat(fx.handler().listRecords("identity_user", Map.of(), 10, 0)).isEmpty();
        }
    }

    @Test
    void publicUser_row_exposesPythonFields() {
        // Given: a user row with an integer admin flag (as SQLite stores it)
        Map<String, Object> row = new HashMap<>();
        row.put("user_id", "u1");
        row.put("display_name", null);
        row.put("is_admin", 1);
        row.put("status", "active");
        row.put("created_at", "ignored");

        // When
        Map<String, Object> out = Service.publicUser(row);

        // Then: exactly user_id, display_name (null kept), is_admin (bool), status
        assertThat(out).containsOnlyKeys("user_id", "display_name", "is_admin", "status");
        assertThat(out).containsEntry("is_admin", true).containsEntry("display_name", null);
    }
}
