/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

/**
 * App-internal ownership handle for an admission permit bound to an execution entry.
 *
 * <p>After a request is bound, only this handle may return the permit before the executor
 * adopts it. Once the executor takes over the ticket into a round lease,
 * {@link #abandonBeforeStart()} returns {@code false} and the lease owns release.</p>
 *
 * @since 0.1.6
 */
public interface ExecutionTicket {
    /**
     * Atomically returns the pre-acquired slot if this handle is still the current
     * execution owner and the execution has not started/adopted.
     *
     * @return {@code true} when this handle abandoned the ticket and returned its slot;
     *         {@code false} when the handle is no longer current, already closed, or adopted
     */
    boolean abandonBeforeStart();
}
