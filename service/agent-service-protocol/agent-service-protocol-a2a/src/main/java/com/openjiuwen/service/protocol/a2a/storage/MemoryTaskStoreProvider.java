/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.storage;

import com.openjiuwen.service.protocol.a2a.spi.A2aTaskStoreProvider;
import com.openjiuwen.service.protocol.a2a.spi.TaskStoreContext;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;

/**
 * Process-local SDK task snapshots.
 *
 * @since 0.1.6
 */
public final class MemoryTaskStoreProvider implements A2aTaskStoreProvider {
    @Override
    public String type() {
        return "memory";
    }

    @Override
    public TaskStore create(TaskStoreContext context) {
        return new InMemoryTaskStore();
    }
}
