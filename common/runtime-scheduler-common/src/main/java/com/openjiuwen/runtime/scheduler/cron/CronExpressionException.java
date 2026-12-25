/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.scheduler.cron;

/**
 * Raised when a cron expression is not valid Python-compatible cron syntax.
 *
 * @since 0.1.5
 */
public class CronExpressionException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates an exception with the given message.
     *
     * @param message human-readable validation failure
     */
    public CronExpressionException(String message) {
        super(message);
    }

    /**
     * Creates an exception with the given message and cause.
     *
     * @param message human-readable validation failure
     * @param cause underlying parser failure
     */
    public CronExpressionException(String message, Throwable cause) {
        super(message, cause);
    }
}
