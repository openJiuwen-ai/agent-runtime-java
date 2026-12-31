/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.TenantKeys;

import java.nio.file.Path;

/**
 * The personal edition: one logical tenant; the identity of the request is ignored
 * (port of {@code single_tenant_strategy}).
 */
enum SingleTenantStrategy implements TenantStrategy {
    INSTANCE;

    @Override
    public String tenantKey(TenantIdentity identity) {
        return TenantKeys.of(TenantIdentity.defaultIdentity());
    }

    @Override
    public AutoCloseable bindRequest(TenantIdentity identity, Path tenantWorkspaceRoot) {
        return () -> { };
    }
}
