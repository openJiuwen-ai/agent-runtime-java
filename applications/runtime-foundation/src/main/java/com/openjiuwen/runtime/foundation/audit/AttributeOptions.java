/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Optional keyword arguments {@code clock} and {@code caller} of Python
 * {@code build_audit_attributes} (foundation/audit/attributes.py), grouped to keep the Java
 * signature short.
 *
 * @param clock time source, {@code null} for a new {@link LocalClock}
 * @param caller caller text, {@code null} to capture it from the stack
 * @since 2026-12-18
 */
public record AttributeOptions(LocalClock clock, String caller) {
    /** No overrides. */
    public static final AttributeOptions DEFAULT = new AttributeOptions(null, null);
}
