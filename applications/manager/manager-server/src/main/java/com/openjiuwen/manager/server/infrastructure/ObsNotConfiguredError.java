/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

/**
 * Port of manager_server/infrastructure/obs.py.
 *
 * <p>The OBS_* credentials or address are incomplete.
 *
 * @since 2026-12-18
 */
public class ObsNotConfiguredError extends ObsError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public ObsNotConfiguredError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message error message
     * @param cause original cause
     */
    public ObsNotConfiguredError(String message, Throwable cause) {
        super(message, cause);
    }
}
