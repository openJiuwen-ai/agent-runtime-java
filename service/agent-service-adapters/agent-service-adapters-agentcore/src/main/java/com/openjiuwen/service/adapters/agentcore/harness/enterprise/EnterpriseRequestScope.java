/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantScope;

import java.nio.file.Path;

/**
 * One request's tenant binding, opened by the server module for a request that carries an identity.
 *
 * <p>Opening the scope creates the workspace layout of the tenant and binds the tenant workspace root on the
 * calling thread, so agent-core's cwd context answers it for the whole request: the file tools and the
 * permission rail confine to the tenant workspace instead of falling back to the personal one. Closing the
 * scope restores the binding that was in place before, which matters because request threads are pooled and a
 * stale binding would leak one tenant's workspace into the next request.
 *
 * <p>The scope is thread bound and must be closed by the same request that opened it, on the same thread.
 *
 * @since 2026-12-22
 */
public interface EnterpriseRequestScope extends AutoCloseable {

    /**
     * Narrows {@link AutoCloseable#close()}: closing never throws, so callers can use try-with-resources
     * without handling a checked exception.
     */
    @Override
    void close();

    /**
     * Opens one tenant scope for the calling thread.
     *
     * @param tenantWorkspaceRoot the workspace root of the tenant, never null
     * @return the scope; close it when the request ends
     */
    static EnterpriseRequestScope open(Path tenantWorkspaceRoot) {
        return TenantScope.open(tenantWorkspaceRoot);
    }

    /**
     * Opens one tenant scope for a request that carries an identity, through the enterprise tenant
     * strategy: binds the tenant context and the workspace root on the calling thread and restores both on
     * close.
     *
     * @param groupId the group of the request
     * @param botId the bot of the request
     * @param userId the user of the request
     * @param agentId the Agent the request names, empty when it names none
     * @param tenantWorkspaceRoot the workspace root of the tenant, never null
     * @return the scope; close it when the request ends
     */
    static EnterpriseRequestScope open(String groupId, String botId, String userId, String agentId,
            Path tenantWorkspaceRoot) {
        AutoCloseable bound = com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantStrategy.multi()
                .bindRequest(new com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantIdentity(groupId,
                        botId, userId, agentId), tenantWorkspaceRoot);
        return () -> {
            try {
                bound.close();
            } catch (Exception error) {
                throw new IllegalStateException("tenant scope cannot be restored", error);
            }
        };
    }
}
