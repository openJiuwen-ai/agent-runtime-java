/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/errors.py {@code TemplateInUseError}.
 *
 * <p>The template is still referenced, so deleting or disabling it is forbidden. {@code code} is mapped to a
 * localized text by the frontend; {@code count} is the number of references. Python subclasses
 * {@code ValueError}, hence {@link IllegalArgumentException}.
 *
 * @since 2026-12-18
 */
public class TemplateInUseError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final String code;

    private final int count;

    /**
     * Creates the error with the default message {@code "<code>: <count>"}.
     *
     * @param code localizable error code
     * @param count number of references
     */
    public TemplateInUseError(String code, int count) {
        this(code, count, null);
    }

    /**
     * Creates the error.
     *
     * @param code localizable error code
     * @param count number of references
     * @param message explicit message; null or empty falls back to {@code "<code>: <count>"}
     */
    public TemplateInUseError(String code, int count, String message) {
        super(message == null || message.isEmpty() ? code + ": " + count : message);
        this.code = code;
        this.count = count;
    }

    /**
     * Returns the localizable error code.
     *
     * @return code
     */
    public String getCode() {
        return code;
    }

    /**
     * Returns the number of references that block the operation.
     *
     * @return reference count
     */
    public int getCount() {
        return count;
    }
}
