/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Port of identity_center/app.py (FastAPI {@code RequestValidationError}, rendered by FastAPI's default
 * {@code request_validation_exception_handler}).
 *
 * <p>Carries pydantic-shaped error entries ({@code type}, {@code loc}, {@code msg}, {@code input}, optional
 * {@code ctx}); {@link ExceptionHandlers} answers 422 {@code {"detail": errors}}.
 *
 * @since 2026-12-18
 */
public class RequestValidationError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final transient List<Map<String, Object>> errors;

    /**
     * Creates the error.
     *
     * @param errors pydantic error entries, in report order
     */
    public RequestValidationError(List<Map<String, Object>> errors) {
        super("request validation failed");
        this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
    }

    /**
     * Error entries.
     *
     * @return entries in report order
     */
    public List<Map<String, Object>> errors() {
        return errors;
    }
}
