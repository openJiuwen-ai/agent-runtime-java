/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.Optional;

/**
 * Port of identity_center/core/auth/providers.py {@code AuthProvider} (protocol).
 *
 * <p>Pluggable authentication provider (the extension point for custom authentication). {@code authenticate}
 * only verifies credentials and returns the user id; JWT issuance is decoupled from the authentication method.
 * Vendors plugging in their own user store / LDAP / OIDC implement another provider and register it with
 * {@link Providers#registerProvider(AuthProvider)} without touching {@link IdentityAuthService} or the schema.
 *
 * @since 2026-12-18
 */
public interface AuthProvider {
    /**
     * Returns the provider name (registry key, also the {@code auth_identity.provider} column value).
     *
     * @return provider name
     */
    String name();

    /**
     * Verifies credentials.
     *
     * @param handler identity database handler
     * @param username user name (already stripped)
     * @param password clear-text password
     * @return the user id on success; empty on failure
     */
    Optional<String> authenticate(DbHandler handler, String username, String password);
}
