/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

/**
 * Port of manager_server/core/instance/link_binding_service.py ({@code LinkBindingConflict}).
 *
 * <p>The request conflicts with the currently active link binding (Python subclass of {@code ValueError}).
 *
 * @since 2026-12-18
 */
public class LinkBindingConflict extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public LinkBindingConflict(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message error message
     * @param cause original error
     */
    public LinkBindingConflict(String message, Throwable cause) {
        super(message, cause);
    }
}
