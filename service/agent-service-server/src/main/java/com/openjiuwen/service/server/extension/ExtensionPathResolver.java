/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.extension;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.agent.TenantKey;

import java.nio.file.Path;

/**
 * Resolves the {@link ExtensionPaths} of a request from its identity, as the session stores do.
 *
 * @since 2026-12-23
 */
public final class ExtensionPathResolver {

    private final Path dataRoot;

    /**
     * Creates the resolver.
     *
     * @param dataRoot data directory of the instance
     */
    public ExtensionPathResolver(Path dataRoot) {
        this.dataRoot = dataRoot.toAbsolutePath().normalize();
    }

    /**
     * Resolves the paths of one request.
     *
     * @param request the request
     * @return the tenant's paths when the request carries an identity, else those of the personal edition
     */
    public ExtensionPaths resolve(E2ARequestContext request) {
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        return identity == null ? ExtensionPaths.personal(dataRoot) : ExtensionPaths.enterprise(dataRoot,
                TenantKey.of(identity.groupId(), identity.botId(), identity.userId()));
    }
}
