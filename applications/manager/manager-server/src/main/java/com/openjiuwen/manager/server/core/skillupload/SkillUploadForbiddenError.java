/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

/**
 * Port of manager_server/core/skill_upload/errors.py {@code SkillUploadForbiddenError}.
 *
 * <p>The caller may not act on the request. HTTP status 403, code {@code SKILL_UPLOAD_FORBIDDEN}.
 *
 * @since 2026-12-18
 */
public class SkillUploadForbiddenError extends SkillUploadError {
    private static final long serialVersionUID = 1L;

    /** Python class attribute {@code status_code}. */
    public static final int STATUS_CODE = 403;

    /** Python class attribute {@code code}. */
    public static final String CODE = "SKILL_UPLOAD_FORBIDDEN";

    /**
     * Creates the error.
     *
     * @param message error message (returned to the client as {@code detail})
     */
    public SkillUploadForbiddenError(String message) {
        super(STATUS_CODE, CODE, message);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param cause underlying error
     */
    public SkillUploadForbiddenError(String message, Throwable cause) {
        super(STATUS_CODE, CODE, message, cause);
    }
}
