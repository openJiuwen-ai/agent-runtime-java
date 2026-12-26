/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.TenantKeys;

import java.nio.file.Path;

/** The enterprise edition: one tenant per request identity (port of {@code multi_tenant_strategy}). */
enum MultiTenantStrategy implements TenantStrategy {

    INSTANCE;

    @Override
    public String tenantKey(TenantIdentity identity) {
        return TenantKeys.of(identity == null ? TenantIdentity.defaultIdentity() : identity);
    }

    @Override
    public AutoCloseable bindRequest(TenantIdentity identity, Path tenantWorkspaceRoot) {
        TenantIdentity bound = identity == null ? TenantIdentity.defaultIdentity() : identity;
        String key = tenantKey(bound);
        TenantContext.Scope context = TenantContext.bind(new TenantContext.Bound(key, bound, tenantWorkspaceRoot));
        TenantScope scope;
        try {
            scope = TenantScope.open(tenantWorkspaceRoot);
        } catch (RuntimeException error) {
            context.close();
            throw error;
        }
        return () -> {
            try {
                scope.close();
            } finally {
                context.close();
            }
        };
    }
}
