/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

/**
 * Port of manager_server/core/skill_upload/errors.py {@code SkillUploadUnavailableError}.
 *
 * <p>The skill upload backend (object storage) is not available. HTTP status 503, code {@code
 * SKILL_UPLOAD_UNAVAILABLE}.
 *
 * @since 2026-12-18
 */
public class SkillUploadUnavailableError extends SkillUploadError {
    private static final long serialVersionUID = 1L;

    /** Python class attribute {@code status_code}. */
    public static final int STATUS_CODE = 503;

    /** Python class attribute {@code code}. */
    public static final String CODE = "SKILL_UPLOAD_UNAVAILABLE";

    /**
     * Creates the error.
     *
     * @param message error message (returned to the client as {@code detail})
     */
    public SkillUploadUnavailableError(String message) {
        super(STATUS_CODE, CODE, message);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param cause underlying error
     */
    public SkillUploadUnavailableError(String message, Throwable cause) {
        super(STATUS_CODE, CODE, message, cause);
    }
}
