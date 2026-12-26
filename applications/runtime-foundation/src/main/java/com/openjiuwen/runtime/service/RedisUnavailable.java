/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (RedisUnavailable): The request requires a Redis client that is not configured.
 * Default code {@code redis_unavailable} via {@link ErrorCode#REDIS_UNAVAILABLE}.
 *
 * @since 2026-12-18
 */
public class RedisUnavailable extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public RedisUnavailable(String message) {
        super(message, ErrorCode.REDIS_UNAVAILABLE);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public RedisUnavailable(String message, String code) {
        super(message, code == null ? ErrorCode.REDIS_UNAVAILABLE : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public RedisUnavailable(String message, Throwable cause) {
        super(message, ErrorCode.REDIS_UNAVAILABLE, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public RedisUnavailable(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.REDIS_UNAVAILABLE : code, cause);
    }
}
