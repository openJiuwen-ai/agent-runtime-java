/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Port of identity_center/infrastructure/config.py (module-level names; the settings class is {@link Settings}).
 *
 * <p>Runtime configuration of the identity service is loaded from {@code .env} / environment variables. In Java the
 * {@code .env} file is imported by {@code spring.config.import} in {@code application.yml}; this class keeps the
 * Python helpers and the {@code LoginSurface} literal values.
 *
 * @since 2026-12-18
 */
public final class Config {
    /** Login surface: management plane. */
    public static final String LOGIN_SURFACE_MANAGER = "manager";

    /** Login surface: user plane. */
    public static final String LOGIN_SURFACE_USER = "user";

    /** Values of the Python {@code LoginSurface = Literal["manager", "user"]} type. */
    public static final Set<String> LOGIN_SURFACES = Set.of(LOGIN_SURFACE_MANAGER, LOGIN_SURFACE_USER);

    /** Values of the {@code federation_oidc_flow} literal. */
    public static final Set<String> FEDERATION_OIDC_FLOWS = Set.of("server_code", "browser_pkce");

    private Config() {
    }

    /**
     * Whether a value is a valid {@code LoginSurface}.
     *
     * @param value candidate (null tolerated)
     * @return true for {@code "manager"} or {@code "user"}
     */
    public static boolean isLoginSurface(Object value) {
        return value instanceof String && LOGIN_SURFACES.contains(value);
    }

    /**
     * Resolves {@code applications/manager/.env} (the unified configuration file of the management plane).
     *
     * <p>Python derives the manager directory from the source file location; a packaged Java service has no
     * source tree, so the manager directory is the given directory (normally the working directory).
     *
     * @param managerDir manager directory
     * @return the {@code .env} file when it exists, otherwise an empty list
     */
    public static List<Path> resolveEnvFiles(Path managerDir) {
        Path envFile = managerDir.resolve(".env");
        return Files.isRegularFile(envFile) ? List.of(envFile) : List.of();
    }
}
