/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

/**
 * Port of manager_server/core/skill_upload/errors.py {@code SkillUploadError}.
 *
 * <p>Domain error of the enterprise per-package skill upload approval, carrying HTTP semantics. Routers translate
 * it to {@code HTTPException(status_code=statusCode(), detail=message())}. The base class itself is a 400
 * {@code SKILL_UPLOAD_INVALID} error like the Python class defaults.
 *
 * @since 2026-12-18
 */
public class SkillUploadError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Python default {@code status_code}. */
    public static final int STATUS_CODE = 400;

    /** Python default {@code code}. */
    public static final String CODE = "SKILL_UPLOAD_INVALID";

    private final int statusCode;
    private final String code;
    private final String message;

    /**
     * Creates a generic upload error (status 400, {@code SKILL_UPLOAD_INVALID}).
     *
     * @param message error message
     */
    public SkillUploadError(String message) {
        this(STATUS_CODE, CODE, message);
    }

    /**
     * Creates an upload error with explicit HTTP semantics (used by the subclasses).
     *
     * @param statusCode HTTP status code
     * @param code machine-readable error code
     * @param message error message
     */
    protected SkillUploadError(int statusCode, String code, String message) {
        super(message);
        this.statusCode = statusCode;
        this.code = code;
        this.message = message;
    }

    /**
     * Creates an upload error with explicit HTTP semantics and a cause.
     *
     * @param statusCode HTTP status code
     * @param code machine-readable error code
     * @param message error message
     * @param cause underlying error
     */
    protected SkillUploadError(int statusCode, String code, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.code = code;
        this.message = message;
    }

    /**
     * HTTP status code (Python {@code status_code}).
     *
     * @return status code
     */
    public int statusCode() {
        return statusCode;
    }

    /**
     * HTTP status code, JavaBean spelling.
     *
     * @return status code
     */
    public int getStatusCode() {
        return statusCode;
    }

    /**
     * Machine-readable error code (Python {@code code}).
     *
     * @return error code
     */
    public String code() {
        return code;
    }

    /**
     * Machine-readable error code, JavaBean spelling.
     *
     * @return error code
     */
    public String getCode() {
        return code;
    }

    /**
     * Error message (Python {@code message}).
     *
     * @return message
     */
    public String message() {
        return message;
    }
}
