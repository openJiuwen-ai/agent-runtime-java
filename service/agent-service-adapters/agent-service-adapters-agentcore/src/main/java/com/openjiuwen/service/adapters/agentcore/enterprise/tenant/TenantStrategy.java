/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import java.nio.file.Path;

/**
 * How a request resolves its tenant and enters the tenant scope (port of the Python {@code tenant_strategy}):
 * the personal edition keeps one logical tenant, the enterprise edition distinguishes each request triple.
 *
 * @since 2026-12-23
 */
public interface TenantStrategy {
    /**
     * Returns the tenant key of a request identity.
     *
     * @param identity the identity of the request
     * @return the tenant key of a request identity
     */
    String tenantKey(TenantIdentity identity);

    /**
     * Enters the tenant scope of one request: binds the tenant context and the workspace root on the calling
     * thread, and restores both when the returned scope is closed.
     *
     * @param identity the identity of the request
     * @param tenantWorkspaceRoot the {@code agent/workspace} directory of the tenant
     * @return the scope
     */
    AutoCloseable bindRequest(TenantIdentity identity, Path tenantWorkspaceRoot);

    /**
     * Returns the strategy of the personal edition: one logical tenant, the default tenant key.
     *
     * @return the strategy of the personal edition: one logical tenant, the default tenant key
     */
    static TenantStrategy single() {
        return SingleTenantStrategy.INSTANCE;
    }

    /**
     * Returns the strategy of the enterprise edition: one tenant per request identity.
     *
     * @return the strategy of the enterprise edition: one tenant per request identity
     */
    static TenantStrategy multi() {
        return MultiTenantStrategy.INSTANCE;
    }
}
