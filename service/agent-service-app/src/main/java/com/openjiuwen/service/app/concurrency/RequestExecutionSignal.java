/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

/**
 * One-shot execution outcome signal bound to a dispatched request.
 *
 * <p>The bus consumer keeps the original delivery open until either the executor reaches
 * its final normal-start check ({@link #onStarted()}) or finishes a deterministic
 * non-execution disposition ({@link #onDeterministicNonExecution()}). Implementations must
 * be thread-safe and idempotent.</p>
 *
 * @since 0.1.6
 */
public interface RequestExecutionSignal {
    /**
     * Signals that the executor passed its final normal-start check and the request is now
     * executing (or, for the no-permit path, has started normally).
     */
    void onStarted();

    /**
     * Signals that the executor deterministically did not start an agent execution.
     */
    void onDeterministicNonExecution();

    /**
     * Signals that a dispatched request failed before normal start (unexpected or recoverable
     * startup failure). The adapter must settle it as reject/retry instead of committing an
     * unexecuted request.
     *
     * <p>The default keeps older adapter implementations binary-compatible by falling back to
     * {@link #onDeterministicNonExecution()}; FEAT-163 adapters override it with the
     * non-committing reject/retry disposition.</p>
     */
    default void onStartFailed() {
        onDeterministicNonExecution();
    }
}
