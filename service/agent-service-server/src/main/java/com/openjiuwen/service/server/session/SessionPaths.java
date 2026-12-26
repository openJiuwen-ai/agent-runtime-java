/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterprisePaths;

import java.nio.file.Path;

/**
 * Resolves the three storage locations of one request from the data root and, for the enterprise edition, the
 * tenant key (design D9, D11, section 5.15).
 *
 * <p>The record carries the session root, the project registry file and the workspace root. The personal
 * edition resolves all three to fixed paths; the enterprise edition places all three under the tenant's
 * directory on the shared volume. Resolution is pure string work: it never touches the file system, and the
 * caller builds a store on the resolved paths for exactly one request.
 *
 * <p>The tenant key is a 32-character lowercase hex digest, so the resolved enterprise paths can never
 * contain a path separator or escape the {@code profile} directory; the paths are still normalized for
 * consistent comparison.
 *
 * <p>The workspace root follows the Python layout in both editions, because the workspace file service reads
 * the tree the Python kernel writes. The session root of the personal edition stays the Java-specific
 * {@code sessions-java} directory it has always been.
 *
 * @param sessionsRoot directory holding one sub-directory per session
 * @param projectsFile path of the {@code projects.json} registry
 * @param workspaceRoot the workspace directory the tenant's file tools confine to
 * @since 2026-12-21
 */
public record SessionPaths(Path sessionsRoot, Path projectsFile, Path workspaceRoot) {

    /**
     * Resolves the personal-edition paths: the session root at {@code <dataRoot>/agent/sessions-java/}, the
     * registry shared with the Python kernel at {@code <dataRoot>/profile/agent/projects.json} and the
     * workspace at {@code <dataRoot>/profile/agent/workspace} (D9).
     *
     * @param dataRoot resolved data directory, never null
     * @return the three fixed personal-edition paths
     */
    public static SessionPaths personal(Path dataRoot) {
        return new SessionPaths(
                dataRoot.resolve("agent").resolve("sessions-java"),
                dataRoot.resolve("profile").resolve("agent").resolve("projects.json"),
                dataRoot.resolve("profile").resolve("agent").resolve("workspace"));
    }

    /**
     * Resolves the enterprise-edition paths of one tenant: all three live under
     * {@code <dataRoot>/profile/profile_<tenantKey>/agent/} (D11), which the shared volume persists.
     *
     * @param dataRoot resolved data directory, never null
     * @param tenantKey tenant key of the request, the 32-character MD5 hex digest
     * @return the three tenant-scoped paths
     */
    public static SessionPaths enterprise(Path dataRoot, String tenantKey) {
        Path agentRoot = EnterprisePaths.tenantAgentRoot(dataRoot, tenantKey);
        return new SessionPaths(
                agentRoot.resolve("sessions-java"),
                agentRoot.resolve("projects.json"),
                EnterprisePaths.tenantWorkspaceRoot(dataRoot, tenantKey));
    }
}
