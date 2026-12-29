/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.approval;

/**
 * Port of manager_server/core/approval/service.py {@code PendingWorkspaceExpandExistsError}.
 *
 * <p>The cluster already has a pending expansion request: creating a duplicate is refused, but the existing order
 * number is returned so the client can confirm it. Python derives it from {@code ValueError}, so it extends
 * {@link IllegalArgumentException}.
 *
 * @since 2026-12-18
 */
public class PendingWorkspaceExpandExistsError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /** Existing pending order number (stripped, empty when unknown). */
    private final String orderNum;

    /** Machine-readable error code ({@link Service#PENDING_WORKSPACE_EXPAND_EXISTS_CODE}). */
    private final String code;

    /**
     * Creates the error with the default message.
     *
     * @param orderNum existing pending order number
     */
    public PendingWorkspaceExpandExistsError(String orderNum) {
        this(orderNum, Service.PENDING_WORKSPACE_EXPAND_EXISTS);
    }

    /**
     * Creates the error.
     *
     * @param orderNum existing pending order number
     * @param message error message
     */
    public PendingWorkspaceExpandExistsError(String orderNum, String message) {
        super(message);
        this.orderNum = orderNum == null ? "" : orderNum.strip();
        this.code = Service.PENDING_WORKSPACE_EXPAND_EXISTS_CODE;
    }

    /**
     * Existing pending order number.
     *
     * @return order number, empty when unknown
     */
    public String getOrderNum() {
        return orderNum;
    }

    /**
     * Error code {@code pending_workspace_expand_exists}.
     *
     * @return error code
     */
    public String getCode() {
        return code;
    }
}
