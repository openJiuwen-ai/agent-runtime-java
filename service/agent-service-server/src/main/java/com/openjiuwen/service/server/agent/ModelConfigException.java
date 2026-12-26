/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

/**
 * Raised when the gateway's {@code config.yaml} cannot be read or parsed.
 *
 * <p>The request handler maps this to {@code AGENT_EXECUTION_ERROR}; a missing file is not an error, it simply
 * means no model is configured.
 *
 * @since 2026-12-18
 */
public class ModelConfigException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message description of the failure
     */
    public ModelConfigException(String message) {
        super(message);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message description of the failure
     * @param cause the underlying failure
     */
    public ModelConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
