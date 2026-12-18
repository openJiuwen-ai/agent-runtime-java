/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (PodsStartingUp).
 *
 * <p>New pods are cold-starting, capacity is temporarily unavailable (a deploy is in flight and the
 * follower waiting room is full or timed out).
 *
 * <p>Semantically different from {@link MaxPodsReached}: this is not the max_pods cap but "deploying, available
 * soon". 2026-09-21 field record: with pc=1 the waiting-room limit pc-1 is 0, so every lock loser landed here;
 * it used to be raised as MaxPodsReached, so clients saw "reached max_pods=400" while far below the cap. When
 * SM maps it to NO_POD_AVAILABLE the message uses cold-start wording (see the SM orchestrator).
 *
 * @since 2026-12-18
 */
public class PodsStartingUp extends AgentRuntimeError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error without a retry interval.
     *
     * @param message error message
     */
    public PodsStartingUp(String message) {
        this(message, null, null);
    }

    /**
     * Creates the error.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public PodsStartingUp(String message, Integer retryAfter) {
        this(message, retryAfter, null);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    public PodsStartingUp(String message, Integer retryAfter, Throwable cause) {
        super(message, ErrorCode.PODS_STARTING_UP, retryAfter, cause);
    }
}
