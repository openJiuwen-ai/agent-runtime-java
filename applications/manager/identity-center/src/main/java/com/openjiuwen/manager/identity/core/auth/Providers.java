/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Port of identity_center/core/auth/providers.py (module-level provider registry).
 *
 * <p>Registry of authentication providers: custom providers are added here for secondary development.
 * {@link LocalPasswordProvider} is registered at class initialisation, as the Python module does on import.
 *
 * @since 2026-12-18
 */
public final class Providers {
    private static final Map<String, AuthProvider> PROVIDERS = new ConcurrentHashMap<>();

    static {
        registerProvider(new LocalPasswordProvider());
    }

    private Providers() {
    }

    /**
     * Registers (or replaces) a provider under its name.
     *
     * @param provider provider to register
     */
    public static void registerProvider(AuthProvider provider) {
        PROVIDERS.put(provider.name(), provider);
    }

    /**
     * Looks up a provider by name.
     *
     * @param name provider name
     * @return the provider, or empty when none is registered under that name
     */
    public static Optional<AuthProvider> getProvider(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(PROVIDERS.get(name));
    }
}
