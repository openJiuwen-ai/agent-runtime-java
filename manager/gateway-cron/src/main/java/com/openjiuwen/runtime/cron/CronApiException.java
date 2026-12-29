/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.springframework.http.HttpStatus;

/**
 * Protocol-shaped cron API failure; mapped to the Python HTTP envelope.
 *
 * @since 0.1.5
 */
public class CronApiException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;
    private final HttpStatus status;

    /**
     * Creates a cron API failure.
     *
     * @param code error code such as BAD_REQUEST or NOT_FOUND
     * @param message user-facing message
     * @param status HTTP status
     */
    public CronApiException(String code, String message, HttpStatus status) {
        super(message);
        this.code = code;
        this.status = status;
    }

    /**
     * Creates a BAD_REQUEST failure.
     *
     * @param message user-facing message
     * @return exception
     */
    public static CronApiException badRequest(String message) {
        return new CronApiException("BAD_REQUEST", message, HttpStatus.BAD_REQUEST);
    }

    /**
     * Creates a NOT_FOUND failure.
     *
     * @param message user-facing message
     * @return exception
     */
    public static CronApiException notFound(String message) {
        return new CronApiException("NOT_FOUND", message, HttpStatus.NOT_FOUND);
    }

    /**
     * Creates an INTERNAL_ERROR failure.
     *
     * @param message user-facing message
     * @return exception
     */
    public static CronApiException internalError(String message) {
        return new CronApiException("INTERNAL_ERROR", message, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    public String getCode() {
        return code;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
