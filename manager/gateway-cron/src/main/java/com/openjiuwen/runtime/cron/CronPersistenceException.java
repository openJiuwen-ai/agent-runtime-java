/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Raised when cron persistence fails (database unreachable, SQL error, etc.).
 *
 * @since 0.1.5
 */
public class CronPersistenceException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a persistence exception.
     *
     * @param message failure description
     * @param cause underlying SQL exception
     */
    public CronPersistenceException(String message, Throwable cause) {
        super(message, cause);
    }
}
