/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.storage;

import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;

import java.util.Map;

/**
 * Persisted metadata for a remote invocation batch stored as an internal A2A task.
 *
 * @since 0.1.6
 */
public final class RemoteBatchShadow {
    public static final String REMOTE_BATCH = "_remote_batch";

    public static final String WAITING_INPUT = "WAITING_INPUT";

    public static final String READY_TO_RESUME = "READY_TO_RESUME";

    private RemoteBatchShadow() {
    }

    /**
     * Determines whether the task holds a remote invocation batch snapshot.
     *
     * @param task task read from the A2A store
     * @return true if the task holds a remote invocation batch snapshot
     */
    public static boolean isShadow(Task task) {
        return task != null && task.status() != null && task.status().state() == TaskState.TASK_STATE_INPUT_REQUIRED
                && task.metadata() != null && task.metadata().get(REMOTE_BATCH) instanceof Map<?, ?>;
    }
}
