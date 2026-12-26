/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.extension;

import java.nio.file.Path;

/**
 * Where the skills and MCP servers of one request live.
 *
 * <p>The directories are those of the Python kernel, so a personal installation keeps its skills and servers when it
 * switches kernels (rule D9). An enterprise request resolves to the directories of its tenant.
 *
 * @param skillsDirectory the managed skills, one directory per skill, and their ledger
 * @param mcpDirectory the MCP definitions and credentials
 * @param scope owner of the connections: empty for the personal edition, else the tenant key
 * @since 2026-12-23
 */
public record ExtensionPaths(Path skillsDirectory, Path mcpDirectory, String scope) {

    /**
     * Resolves the paths of the personal edition.
     *
     * @param dataRoot data directory
     * @return the paths
     */
    public static ExtensionPaths personal(Path dataRoot) {
        return of(dataRoot.resolve("profile").resolve("agent"), "");
    }

    /**
     * Resolves the paths of one tenant.
     *
     * @param dataRoot data directory
     * @param tenantKey tenant key of the request
     * @return the paths
     */
    public static ExtensionPaths enterprise(Path dataRoot, String tenantKey) {
        return of(dataRoot.resolve("profile").resolve("profile_" + tenantKey).resolve("agent"), tenantKey);
    }

    private static ExtensionPaths of(Path agentRoot, String scope) {
        Path workspace = agentRoot.resolve("workspace");
        return new ExtensionPaths(workspace.resolve("skills"), workspace.resolve("mcp"), scope);
    }
}
