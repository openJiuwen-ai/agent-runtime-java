/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * An error the runtime reports to a caller.
 *
 * <p>The message must not contain stack traces or sensitive data.
 *
 * @param code stable error code the caller can react to
 * @param message explanation of the error
 * @since 0.1.6
 */
public record RuntimeError(String code, String message) {

    public RuntimeError {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code is required");
        }
    }

    /**
     * Creates an error.
     *
     * @param code public error code
     * @param message client-visible error description
     * @return error carrying the supplied code and message
     */
    public static RuntimeError of(String code, String message) {
        return new RuntimeError(code, message);
    }
}
