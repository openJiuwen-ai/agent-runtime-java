/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory.lite;

import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreProvider;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;

import java.nio.file.Path;

/**
 * Registers the in-process lite track as a regular MemoryStore provider.
 *
 * <p>The provider is selected by the same {@code memory.provider} setting as
 * the external engines. Its storage root is a deployment concern, not a
 * public memory request field.</p>
 *
 * @since 0.1.0
 */
public final class LiteMemoryStoreProvider implements MemoryStoreProvider {
    private final Path workspaceRoot;

    public LiteMemoryStoreProvider(Path workspaceRoot) {
        this.workspaceRoot = java.util.Objects.requireNonNull(workspaceRoot, "workspaceRoot");
    }

    @Override
    public String providerName() {
        return LiteMemoryStore.PROVIDER;
    }

    @Override
    public MemoryStore create(String apiKey, MiddlewareProperties.Memory memory) {
        return new LiteMemoryStore(workspaceRoot);
    }
}
