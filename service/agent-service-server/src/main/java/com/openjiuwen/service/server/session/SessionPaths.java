/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.nio.file.Path;

/**
 * Resolves the two storage locations of one request from the data root and, for the enterprise edition, the
 * tenant key (design D9, D11, section 5.15).
 *
 * <p>The record carries the session root and the project registry file. The personal edition resolves both
 * to the fixed paths the Python kernel uses; the enterprise edition places both under the tenant's directory
 * on the shared volume. Resolution is pure string work: it never touches the file system, and the caller
 * builds a store on the resolved paths for exactly one request.
 *
 * <p>The tenant key is a 32-character lowercase hex digest, so the resolved enterprise paths can never
 * contain a path separator or escape the {@code profile} directory; the paths are still normalized for
 * consistent comparison.
 *
 * @param sessionsRoot directory holding one sub-directory per session
 * @param projectsFile path of the {@code projects.json} registry
 * @since 2026-12-21
 */
public record SessionPaths(Path sessionsRoot, Path projectsFile) {

    /** Segment of the tenant directory prefix under {@code profile}. */
    static final String TENANT_DIR_PREFIX = "profile_";

    /**
     * Resolves the personal-edition paths: the session root at {@code <dataRoot>/agent/sessions-java/} and
     * the registry shared with the Python kernel at {@code <dataRoot>/profile/agent/projects.json} (D9).
     *
     * @param dataRoot resolved data directory, never null
     * @return the two fixed personal-edition paths
     */
    public static SessionPaths personal(Path dataRoot) {
        return new SessionPaths(
                dataRoot.resolve("agent").resolve("sessions-java"),
                dataRoot.resolve("profile").resolve("agent").resolve("projects.json"));
    }

    /**
     * Resolves the enterprise-edition paths of one tenant: both live under
     * {@code <dataRoot>/profile/profile_<tenantKey>/agent/} (D11), which the shared volume persists.
     *
     * @param dataRoot resolved data directory, never null
     * @param tenantKey tenant key of the request, the 32-character MD5 hex digest
     * @return the two tenant-scoped paths
     */
    public static SessionPaths enterprise(Path dataRoot, String tenantKey) {
        Path tenantRoot = dataRoot.resolve("profile")
                .resolve(TENANT_DIR_PREFIX + tenantKey)
                .resolve("agent");
        return new SessionPaths(
                tenantRoot.resolve("sessions-java"),
                tenantRoot.resolve("projects.json"));
    }
}
