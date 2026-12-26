/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/infrastructure/dev_mode.py.
 *
 * <p>Opt-in local UI development: save Manager data without contacting a cluster.
 *
 * @since 2026-12-18
 */
@Component
public class DevMode {
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "::1", "localhost");

    private final Settings settings;

    /**
     * Creates the dev-mode probe.
     *
     * @param settings manager settings
     */
    public DevMode(Settings settings) {
        this.settings = settings;
    }

    /**
     * Whether offline local development is active ({@code MANAGER_DEV_OFFLINE}).
     *
     * @return true when cluster probes and config delivery must be simulated
     * @throws IllegalStateException when offline mode is requested outside the local development launcher, a
     *     loopback {@code MANAGER_REST_HOST} and SQLite (Python {@code RuntimeError})
     */
    public boolean offlineDevEnabled() {
        if (!settings.devOffline()) {
            return false;
        }
        if (!(settings.localDev()
            && LOOPBACK_HOSTS.contains(settings.restHost())
            && "sqlite".equals(settings.dbType().toLowerCase(Locale.ROOT)))) {
            throw new IllegalStateException(
                "MANAGER_DEV_OFFLINE requires the local development launcher, "
                    + "a loopback MANAGER_REST_HOST and SQLite.");
        }
        return true;
    }
}
