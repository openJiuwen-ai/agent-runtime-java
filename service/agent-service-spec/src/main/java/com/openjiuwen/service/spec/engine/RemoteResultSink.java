/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Receives the results of remote operations that arrive after the call returned.
 *
 * <p>The runtime engine gives a sink to a {@link RemoteInvoker}. When a remote capability
 * delivers a result later, for example through a callback, the invoker hands it to the sink, and
 * the engine wakes the goal that waits for it.
 *
 * @since 0.1.6
 */
@FunctionalInterface
public interface RemoteResultSink {

    /**
     * Hands in a result.
     *
     * @param result the result, carrying the identifier of the operation
     * @return {@code true} when a goal waited for the operation
     */
    boolean accept(RemoteResult result);
}
