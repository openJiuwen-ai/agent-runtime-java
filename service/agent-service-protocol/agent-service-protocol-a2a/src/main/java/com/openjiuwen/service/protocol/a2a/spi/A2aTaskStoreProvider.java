/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.spi;

import org.a2aproject.sdk.server.tasks.TaskStore;

/**
 * Creates a raw SDK store per application and agent. The engine's goals and checkpoints are separate.
 *
 * @since 0.1.6
 */
public interface A2aTaskStoreProvider {
    /**
     * Unique nonblank type. The name memory is reserved for the built-in implementation.
     *
     * @return configuration key identifying the provider
     */
    String type();

    /**
     * Return an isolated store. Register cleanup for owned resources using the supplied context.
     *
     * @param context agent scope and resource cleanup registration
     * @return task store isolated to the given agent
     */
    TaskStore create(TaskStoreContext context);
}
