/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.constraints.Size;

/**
 * {@link Size} on a {@link String} counted in Unicode code points, like pydantic {@code min_length} /
 * {@code max_length} on {@code str} (Python {@code len(str)}).
 *
 * <p>Hibernate Validator's built-in validator counts UTF-16 code units, so a string with characters outside the
 * Basic Multilingual Plane (emoji, rare CJK) would be rejected earlier than in Python. This validator is
 * registered through {@code META-INF/services/jakarta.validation.ConstraintValidator}, which Hibernate Validator
 * adds next to its own validators; for a {@code String} element it is the most specific match and wins over the
 * built-in {@code CharSequence} one. Every {@code @Size} on a {@code String} in this application (request
 * records, query parameters, container elements such as {@code List<@Size String>}) therefore keeps the
 * {@code Size} constraint code and its {@code min}/{@code max} attributes for the 422 error mapping, and only the
 * counting changes.
 *
 * @since 2026-12-18
 */
public final class CodePointSizeValidator implements ConstraintValidator<Size, String> {
    private int min;

    private int max;

    @Override
    public void initialize(Size constraint) {
        if (constraint.min() < 0) {
            throw new IllegalArgumentException("The min parameter cannot be negative.");
        }
        if (constraint.max() < 0) {
            throw new IllegalArgumentException("The max parameter cannot be negative.");
        }
        if (constraint.max() < constraint.min()) {
            throw new IllegalArgumentException("The length cannot be negative.");
        }
        this.min = constraint.min();
        this.max = constraint.max();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        int length = value.codePointCount(0, value.length());
        return length >= min && length <= max;
    }
}
