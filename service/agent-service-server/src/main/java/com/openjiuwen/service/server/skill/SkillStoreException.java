/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

/**
 * The skills directory or its ledger could not be read or written; nothing was changed.
 *
 * @since 2026-12-23
 */
final class SkillStoreException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the failure.
     *
     * @param message text for the user
     */
    SkillStoreException(String message) {
        super(message);
    }

    /**
     * Creates the failure.
     *
     * @param message text for the user
     * @param cause the file system error
     */
    SkillStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
