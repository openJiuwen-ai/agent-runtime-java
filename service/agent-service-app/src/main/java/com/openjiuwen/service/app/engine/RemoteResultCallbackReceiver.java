/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import org.a2aproject.sdk.spec.Task;

/**
 * Receives a task that a remote agent delivered by calling the runtime back.
 *
 * <p>The A2A callback endpoint offers every task to the registered receivers before it looks for
 * the task in its own records.
 *
 * @since 0.1.6
 */
public interface RemoteResultCallbackReceiver {
    /**
     * Takes a task that a remote agent delivered.
     *
     * @param task the task of the remote agent
     * @return {@code true} when the task belongs to an operation the receiver is waiting for
     */
    boolean accept(Task task);
}
