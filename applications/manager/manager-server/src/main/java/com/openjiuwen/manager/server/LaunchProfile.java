/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Optional;

/**
 * Port of manager_server/start_services.py (enum {@code LaunchProfile}).
 *
 * <p>What the one-command launcher starts: {@code all} (API + UI, default), {@code manager} (API only) or
 * {@code web} (UI only).
 *
 * @since 2026-12-18
 */
public enum LaunchProfile {
    /** Manager API and Web UI. */
    ALL("all"),
    /** Manager API only. */
    API("manager"),
    /** Manager Web UI only. */
    UI("web");

    private final String value;

    LaunchProfile(String value) {
        this.value = value;
    }

    /**
     * Command-line value.
     *
     * @return value
     */
    @JsonValue
    public String value() {
        return value;
    }

    /**
     * Looks up a profile by its command-line value.
     *
     * @param value command-line value
     * @return profile, empty for an unknown value
     */
    public static Optional<LaunchProfile> fromValue(String value) {
        for (LaunchProfile profile : values()) {
            if (profile.value.equals(value)) {
                return Optional.of(profile);
            }
        }
        return Optional.empty();
    }
}
