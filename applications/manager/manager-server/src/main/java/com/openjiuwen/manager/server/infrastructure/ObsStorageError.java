/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

/**
 * Port of manager_server/infrastructure/obs.py.
 *
 * <p>Error response returned by the object store (the Java counterpart of MinIO's {@code minio.error.S3Error}
 * that callers of {@code obs.get_client()} catch). {@link #code()} carries the S3 error code such as
 * {@code NoSuchKey}.
 *
 * @since 2026-12-18
 */
public class ObsStorageError extends ObsError {
    private static final long serialVersionUID = 1L;

    private final String code;

    private final int status;

    /**
     * Creates the error.
     *
     * @param code S3 error code (may be empty)
     * @param message S3 error message
     * @param status HTTP status code
     */
    public ObsStorageError(String code, String message, int status) {
        super(message);
        this.code = code == null ? "" : code;
        this.status = status;
    }

    /**
     * Returns the S3 error code.
     *
     * @return error code, empty when unknown
     */
    public String code() {
        return code;
    }

    /**
     * Returns the HTTP status.
     *
     * @return the HTTP status code
     */
    public int status() {
        return status;
    }
}
