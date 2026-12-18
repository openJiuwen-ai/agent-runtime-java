/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link Providers} (port of the provider registry of identity_center/core/auth/providers.py).
 *
 * @since 2026-12-18
 */
class ProvidersTest {
    @TempDir
    Path tmp;

    @Test
    void getProvider_default_localRegistered() {
        // Given: the registry after class initialisation (Python registers on import)
        // When / Then
        assertThat(Providers.getProvider("local")).get().isInstanceOf(LocalPasswordProvider.class);
        assertThat(Providers.getProvider("unknown-provider")).isEmpty();
        assertThat(Providers.getProvider(null)).isEmpty();
    }

    @Test
    void registerProvider_customProvider_usedByLogin() {
        try (AuthTestFixture fx = AuthTestFixture.open(tmp)) {
            // Given: an active user and a custom provider that accepts one fixed secret for that user
            fx.createLocalUser("carol", "local-pw", "active", false);
            Providers.registerProvider(new FixedProvider());

            // When: logging in through the custom provider
            AuthResult ok = fx.authService().login("carol", "ldap-secret", "providers-test-fixed", "manager");
            AuthResult bad = fx.authService().login("carol", "local-pw", "providers-test-fixed", "manager");

            // Then: issuance is independent of the authentication method
            assertThat(ok.isError()).isFalse();
            assertThat(ok.bundle()).containsKey("access_token");
            assertThat(bad.error()).isEqualTo("bad_credentials");
        }
    }

    @Test
    void localProvider_emptyUserId_rejected() {
        try (AuthTestFixture fx = AuthTestFixture.open(tmp)) {
            // Given: a local identity row whose user_id is empty
            Map<String, Object> identity = new LinkedHashMap<>();
            identity.put("user_id", "");
            identity.put("provider", "local");
            identity.put("external_subject", "ghost");
            identity.put("credential", Password.hashPassword("pw"));
            identity.put("created_at", fx.clock().instant());
            identity.put("updated_at", fx.clock().instant());
            fx.handler().create("auth_identity", identity);

            // When / Then: Python "str(user_id or '') or None"
            assertThat(new LocalPasswordProvider().authenticate(fx.handler(), "ghost", "pw")).isEmpty();
        }
    }

    /** Custom provider for the registry test. */
    private static final class FixedProvider implements AuthProvider {
        @Override
        public String name() {
            return "providers-test-fixed";
        }

        @Override
        public Optional<String> authenticate(DbHandler handler, String username, String password) {
            return "ldap-secret".equals(password) ? Optional.of(username) : Optional.empty();
        }
    }
}
