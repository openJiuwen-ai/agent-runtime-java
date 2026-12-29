/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

/**
 * Port of manager_server/core/deployment/service.py {@code DeploymentError}.
 *
 * <p>Business error of the deployment domain; the router maps {@link #getStatusCode()} to the HTTP status.
 *
 * @since 2026-12-18
 */
public class DeploymentError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Default HTTP status (Python default {@code status_code=400}). */
    public static final int DEFAULT_STATUS_CODE = 400;

    private final int statusCode;

    /**
     * Creates an error with the default status 400.
     *
     * @param message error message
     */
    public DeploymentError(String message) {
        this(message, DEFAULT_STATUS_CODE);
    }

    /**
     * Creates an error with an explicit HTTP status.
     *
     * @param message error message
     * @param statusCode HTTP status code
     */
    public DeploymentError(String message, int statusCode) {
        super(message);
        this.statusCode = statusCode;
    }

    /**
     * Creates an error with an explicit HTTP status and a cause.
     *
     * @param message error message
     * @param statusCode HTTP status code
     * @param cause cause
     */
    public DeploymentError(String message, int statusCode, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    /**
     * HTTP status the router maps this error to.
     *
     * @return status code
     */
    public int getStatusCode() {
        return statusCode;
    }
}
