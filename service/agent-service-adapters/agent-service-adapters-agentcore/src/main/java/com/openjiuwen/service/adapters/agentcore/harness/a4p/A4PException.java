/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

/**
 * A fail-closed A4P protocol or authorization error carrying a stable code.
 *
 * @since 2026-12-30
 */
public class A4PException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * Creates the error.
     *
     * @param code stable error code
     * @param message human readable message
     */
    public A4PException(String code, String message) {
        super(message);
        this.code = code == null || code.isBlank() ? "A4P_INVALID" : code;
    }

    /**
     * Creates the error with a cause.
     *
     * @param code stable error code
     * @param message human readable message
     * @param cause underlying failure
     */
    public A4PException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code == null || code.isBlank() ? "A4P_INVALID" : code;
    }

    /**
     * Returns the stable error code.
     *
     * @return the error code
     */
    public String code() {
        return code;
    }
}
