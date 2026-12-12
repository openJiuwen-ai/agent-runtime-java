/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.RuntimeError;

/**
 * Thrown when the engine cannot accept a request.
 *
 * @since 0.1.6
 */
public class EngineRequestException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final RuntimeError error;

    /**
     * Creates the exception.
     *
     * @param newError description of what could not be accepted
     */
    public EngineRequestException(RuntimeError newError) {
        super(newError.message());
        this.error = newError;
    }

    /**
     * Returns the description of the rejection.
     *
     * @return the error
     */
    public RuntimeError getError() {
        return error;
    }
}
