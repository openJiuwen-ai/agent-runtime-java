/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * The agent could not decide where an input belongs. The runtime engine rejects the input with
 * the error; the input starts no goal and is given to no goal.
 *
 * @since 0.1.6
 */
public class InputDecisionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final RuntimeError error;

    /**
     * Creates the exception.
     *
     * @param failure the error to return to the caller
     */
    public InputDecisionException(RuntimeError failure) {
        super(failure == null ? "the input could not be placed" : failure.message());
        error = failure;
    }

    /**
     * Returns the error to return to the caller.
     *
     * @return the error
     */
    public RuntimeError error() {
        return error;
    }
}
