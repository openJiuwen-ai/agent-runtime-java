/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/core/template/errors.py {@code TemplateValidationError}.
 *
 * <p>Template field validation failed (localizable). {@code code} is mapped to a localized text by the frontend;
 * {@code fields} carries interpolation values such as {@code name} / {@code names}. Python subclasses
 * {@code ValueError}, hence {@link IllegalArgumentException}.
 *
 * @since 2026-12-18
 */
public class TemplateValidationError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final String code;

    private final transient Map<String, Object> fields;

    /**
     * Creates the error without interpolation fields.
     *
     * @param code localizable error code
     * @param message human-readable message
     */
    public TemplateValidationError(String code, String message) {
        this(code, message, Map.of());
    }

    /**
     * Creates the error (Python {@code TemplateValidationError(code, message, **fields)}).
     *
     * @param code localizable error code
     * @param message human-readable message
     * @param fields interpolation fields, kept in insertion order
     */
    public TemplateValidationError(String code, String message, Map<String, ?> fields) {
        super(message);
        this.code = code;
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields == null ? Map.of() : fields));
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
     * Returns the interpolation fields (read-only, insertion ordered).
     *
     * @return fields
     */
    public Map<String, Object> getFields() {
        return fields;
    }
}
