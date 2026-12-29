/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.approval;

/**
 * Port of manager_server/core/approval/service.py {@code ApprovalOrderExpiredError}.
 *
 * <p>The approval order is no longer valid: the same upload_id was resubmitted, or an expired order is still being
 * acted on. Python derives it from {@code ValueError}, so it extends {@link IllegalArgumentException}; routers map
 * it to HTTP 409 before the generic 400 handling.
 *
 * @since 2026-12-18
 */
public class ApprovalOrderExpiredError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public ApprovalOrderExpiredError(String message) {
        super(message);
    }
}
