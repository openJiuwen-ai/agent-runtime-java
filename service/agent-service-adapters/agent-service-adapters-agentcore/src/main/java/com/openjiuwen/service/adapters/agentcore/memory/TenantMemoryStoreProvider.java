/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryApi;
import com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStore;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;

/**
 * Creates the governed store for one checked tenant identity.
 *
 * @since 0.1.0
 */
public final class TenantMemoryStoreProvider implements AutoCloseable {
    private final TenantMemoryStorePool pool;

    public TenantMemoryStoreProvider() {
        this.pool = new TenantMemoryStorePool(
                (configuration, apiKey) -> new Jiuwen2MemoryApi(
                        configuration.getEndpoint(),
                        configuration,
                        apiKey
                )
        );
    }

    /**
     * Creates or reuses the store for one checked tenant identity.
     *
     * @param options checked tenant scope
     * @param memory middleware memory configuration
     * @param apiKey decrypted memory API key
     * @return tenant-scoped memory store
     */
    public Jiuwen2MemoryStore create(
            com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions options,
            MiddlewareProperties.Memory memory,
            String apiKey
    ) {
        return pool.get(options, memory, apiKey).store();
    }

    @Override
    public void close() {
        pool.close();
    }
}
