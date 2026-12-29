/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (KubernetesUnavailable): Kubernetes operations are absent, closed, or unreachable.
 * Default code {@code kubernetes_unavailable} via {@link ErrorCode#KUBERNETES_UNAVAILABLE}.
 *
 * @since 2026-12-18
 */
public class KubernetesUnavailable extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public KubernetesUnavailable(String message) {
        super(message, ErrorCode.KUBERNETES_UNAVAILABLE);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public KubernetesUnavailable(String message, String code) {
        super(message, code == null ? ErrorCode.KUBERNETES_UNAVAILABLE : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public KubernetesUnavailable(String message, Throwable cause) {
        super(message, ErrorCode.KUBERNETES_UNAVAILABLE, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public KubernetesUnavailable(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.KUBERNETES_UNAVAILABLE : code, cause);
    }
}
