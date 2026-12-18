/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.Optional;

import com.openjiuwen.runtime.service.FrameworkError;

/**
 * Port of agent_runtime/errors.py (AgentRuntimeError).
 *
 * <p>Base class of the agent-runtime business exceptions. Only the overload kinds carry {@code retry_after}
 * (seconds). Facades propagate these exceptions in-process (SM to RM and back); HTTP handlers catch them and map
 * them to {@code ResponseEnvelope(ok=false, error_code, retry_after)}.
 *
 * <p>Python resolves the code with {@code getattr(type(self), "code", ErrorCode.VALIDATION)}; the base class
 * inherits {@code FrameworkError.code = "internal"}, so the {@code VALIDATION} fallback never applies and a
 * direct instance of this base class carries the framework {@code internal} code (HTTP 500).
 *
 * @since 2026-12-18
 */
public class AgentRuntimeError extends FrameworkError {
    private static final long serialVersionUID = 1L;

    private final Integer retryAfter;

    /**
     * Creates a base error with the inherited framework code {@code internal} and no retry interval.
     *
     * @param message error message
     */
    public AgentRuntimeError(String message) {
        this(message, com.openjiuwen.runtime.service.ErrorCode.INTERNAL, null, null);
    }

    /**
     * Creates a base error with the inherited framework code {@code internal}.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public AgentRuntimeError(String message, Integer retryAfter) {
        this(message, com.openjiuwen.runtime.service.ErrorCode.INTERNAL, retryAfter, null);
    }

    /**
     * Creates an error with an explicit business code (used by the subclasses).
     *
     * @param message error message
     * @param code business error code (see {@link ErrorCode})
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    protected AgentRuntimeError(String message, String code, Integer retryAfter, Throwable cause) {
        super(message, code, cause);
        this.retryAfter = retryAfter;
    }

    /**
     * Suggested retry interval in seconds (Python attribute {@code retry_after}).
     *
     * @return the interval, or {@code null} when the error is not retryable by contract
     */
    public Integer retryAfter() {
        return retryAfter;
    }

    /**
     * Same as {@link #retryAfter()} as an {@link Optional}.
     *
     * @return the interval when present
     */
    public Optional<Integer> retryAfterOptional() {
        return Optional.ofNullable(retryAfter);
    }
}
