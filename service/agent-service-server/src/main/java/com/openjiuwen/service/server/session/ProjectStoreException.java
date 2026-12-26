/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

/**
 * Project-domain failure carrying the stable Web RPC error code the handler answers with.
 *
 * <p>The code is one of {@code BAD_REQUEST}, {@code CONFLICT}, {@code FORBIDDEN} and
 * {@code PROJECT_DIR_MISSING}; it is passed to the client unchanged (design section 5.7).
 *
 * @since 2026-12-21
 */
public final class ProjectStoreException extends RuntimeException {

    private final String code;

    /**
     * Creates a coded project failure.
     *
     * @param code the stable public error code
     * @param message the public message
     */
    public ProjectStoreException(String code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * Returns the stable public error code.
     *
     * @return the stable public error code
     */
    public String code() {
        return code;
    }
}
