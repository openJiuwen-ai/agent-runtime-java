/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (CacheUnavailable): The cache is absent, closed, unreachable, or contains invalid data.
 * Default code {@code cache_unavailable} via {@link ErrorCode#CACHE_UNAVAILABLE}.
 *
 * @since 2026-12-18
 */
public class CacheUnavailable extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public CacheUnavailable(String message) {
        super(message, ErrorCode.CACHE_UNAVAILABLE);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public CacheUnavailable(String message, String code) {
        super(message, code == null ? ErrorCode.CACHE_UNAVAILABLE : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public CacheUnavailable(String message, Throwable cause) {
        super(message, ErrorCode.CACHE_UNAVAILABLE, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public CacheUnavailable(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.CACHE_UNAVAILABLE : code, cause);
    }
}
