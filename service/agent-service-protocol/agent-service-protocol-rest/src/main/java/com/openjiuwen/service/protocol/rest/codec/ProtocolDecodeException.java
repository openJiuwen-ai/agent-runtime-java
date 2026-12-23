/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.codec;

/**
 * Thrown when a protocol adapter cannot decode a request.
 *
 * <p>The message must not contain the raw request body.
 *
 * @since 0.1.6
 */
public class ProtocolDecodeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message explanation of what could not be decoded
     */
    public ProtocolDecodeException(String message) {
        super(message);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message explanation of what could not be decoded
     * @param cause the underlying exception
     */
    public ProtocolDecodeException(String message, Throwable cause) {
        super(message, cause);
    }
}
