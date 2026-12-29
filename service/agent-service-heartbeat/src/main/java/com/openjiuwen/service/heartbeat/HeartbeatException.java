/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

/**
 * Protocol-shaped heartbeat API failure mapped by the method dispatcher.
 *
 * @since 0.1.6
 */
public class HeartbeatException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * Creates a heartbeat API failure.
     *
     * @param code BAD_REQUEST, FORBIDDEN, NOT_FOUND, CONFLICT or SERVICE_UNAVAILABLE
     * @param message user-facing message
     */
    public HeartbeatException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }

    /**
     * Creates a BAD_REQUEST failure.
     *
     * @param message message
     * @return exception
     */
    public static HeartbeatException badRequest(String message) {
        return new HeartbeatException("BAD_REQUEST", message);
    }

    /**
     * Creates a FORBIDDEN failure.
     *
     * @param message message
     * @return exception
     */
    public static HeartbeatException forbidden(String message) {
        return new HeartbeatException("FORBIDDEN", message);
    }

    /**
     * Creates a NOT_FOUND failure.
     *
     * @param message message
     * @return exception
     */
    public static HeartbeatException notFound(String message) {
        return new HeartbeatException("NOT_FOUND", message);
    }
}
