/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

/**
 * The configuration file has a shape the writer cannot edit safely.
 *
 * <p>The writer edits {@code models.defaults} in place on the original text (design section 5.11). When the file
 * uses a construct that would make an in-place edit ambiguous, such as a flow-style mapping or an anchor, it
 * refuses rather than write a result whose meaning changed. The caller answers {@code INTERNAL_ERROR}; the
 * original file is left untouched.
 *
 * @since 2026-12-21
 */
public final class ConfigWriteException extends RuntimeException {

    /**
     * Creates the failure.
     *
     * @param message what made the file unsafe to edit
     */
    public ConfigWriteException(String message) {
        super(message);
    }

    /**
     * Creates the failure with a cause.
     *
     * @param message what made the file unsafe to edit
     * @param cause the underlying failure
     */
    public ConfigWriteException(String message, Throwable cause) {
        super(message, cause);
    }
}
