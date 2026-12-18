/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/expert_package_template.py {@code ExpertPackageTemplateConflict}.
 *
 * <p>The expert package template was modified by someone else; overwriting it with a stale snapshot is refused.
 * The template router maps it to HTTP 409 with {@code {"code": "stale_template", "message": ...}}.
 *
 * @since 2026-12-18
 */
public class ExpertPackageTemplateConflict extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the conflict.
     *
     * @param message error message
     */
    public ExpertPackageTemplateConflict(String message) {
        super(message);
    }
}
