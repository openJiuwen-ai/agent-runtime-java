/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (FrameworkError): base exception of the framework. {@link #code()} is
 * the error code, {@code internal} by default. The outer error handling normalizes it into
 * {@code ResponseEnvelope(ok=false, error_code, error_message)} and never returns a bare 500 page.
 *
 * <p>Applications subclass it and pass their own code, for example
 * {@code super(message, "SCOPE_FULL")}.
 *
 * @since 2026-12-18
 */
public class FrameworkError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * Creates the error with an empty message and code {@code internal}.
     */
    public FrameworkError() {
        this("", null);
    }

    /**
     * Creates the error with code {@code internal}.
     *
     * @param message error message
     */
    public FrameworkError(String message) {
        this(message, null);
    }

    /**
     * Creates the error with an explicit code.
     *
     * @param message error message
     * @param code error code, {@code null} for {@code internal}
     */
    public FrameworkError(String message, String code) {
        super(message);
        this.code = code == null ? ErrorCode.INTERNAL : code;
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for {@code internal}
     * @param cause original exception
     */
    public FrameworkError(String message, String code, Throwable cause) {
        super(message, cause);
        this.code = code == null ? ErrorCode.INTERNAL : code;
    }

    /**
     * Error code.
     *
     * @return the code
     */
    public String code() {
        return code;
    }

    /**
     * Message text, {@code ""} when none was given (Python {@code message} property).
     *
     * @return the message
     */
    public String message() {
        String text = getMessage();
        return text == null ? "" : text;
    }
}
