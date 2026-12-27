/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

/**
 * Ownership handle for a pre-acquired admission permit held by a poll/response scope.
 *
 * <p>Closing is atomic with respect to the underlying ticket: only the current owner may
 * close it, and closing an already transferred or closed handle returns {@code false}
 * without releasing the permit again.</p>
 *
 * @since 0.1.6
 */
public interface PollTicket {
    /**
     * Atomically closes this handle and returns its pre-acquired slot when this handle is
     * still the current owner.
     *
     * @return {@code true} when this handle closed the ticket; {@code false} when the handle
     *         is no longer current (transferred or already closed)
     */
    boolean closeIfCurrent();
}
