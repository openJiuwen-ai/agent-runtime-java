/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Directory layout of the enterprise edition, shared by the server module and the enterprise implementation.
 *
 * <p>The layout is the one the Python kernel uses (design D11): every tenant lives in its own directory under
 * {@code profile}, named by the tenant key. The session root and the project registry file of one tenant are
 * derived by the server's {@code SessionPaths}; this class derives the parts the adapter and the harness need.
 *
 * <p>The tenant key is a 32-character lowercase hex digest, so the derived paths can never escape the
 * {@code profile} directory. The key is still validated here: a blank key or one that carries path syntax is
 * refused instead of resolved.
 *
 * @since 2026-12-22
 */
public final class EnterprisePaths {

    /** Segment of the tenant directory prefix under {@code profile}, shared with the Python kernel. */
    public static final String TENANT_DIR_PREFIX = "profile_";

    private EnterprisePaths() {
    }

    /**
     * The directory of one tenant under the data root.
     *
     * @param dataRoot resolved data directory, never null
     * @param tenantKey tenant key of the request, the 32-character MD5 hex digest
     * @return the tenant directory
     */
    public static Path tenantProfileDirectory(Path dataRoot, String tenantKey) {
        return dataRoot.resolve("profile").resolve(TENANT_DIR_PREFIX + requireTenantKey(tenantKey));
    }

    /**
     * The agent root of one tenant: sessions, the project registry and the workspace live under it.
     *
     * @param dataRoot resolved data directory, never null
     * @param tenantKey tenant key of the request, never blank
     * @return the agent root directory
     */
    public static Path tenantAgentRoot(Path dataRoot, String tenantKey) {
        return tenantProfileDirectory(dataRoot, tenantKey).resolve("agent");
    }

    /**
     * The workspace root of one tenant: the directory the file tools and the permission rail confine to.
     *
     * @param dataRoot resolved data directory, never null
     * @param tenantKey tenant key of the request, never blank
     * @return the workspace root directory
     */
    public static Path tenantWorkspaceRoot(Path dataRoot, String tenantKey) {
        return tenantAgentRoot(dataRoot, tenantKey).resolve("workspace");
    }

    private static String requireTenantKey(String tenantKey) {
        Objects.requireNonNull(tenantKey, "tenantKey is required");
        String key = tenantKey.strip();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("tenantKey is required");
        }
        if (key.contains("/") || key.contains("\\") || key.contains("\0") || ".".equals(key) || "..".equals(key)) {
            throw new IllegalArgumentException("tenantKey must not contain path syntax");
        }
        return key;
    }
}
