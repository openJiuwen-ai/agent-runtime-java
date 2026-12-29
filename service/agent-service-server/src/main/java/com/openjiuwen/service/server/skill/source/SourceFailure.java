/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

/**
 * A skill source cannot do what was asked. The message is the one the user sees.
 *
 * @since 2026-12-28
 */
final class SourceFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * Creates the failure.
     *
     * @param code business code, null when only the caller can tell it
     * @param message text for the user, without a credential or the query of an address
     */
    SourceFailure(String code, String message) {
        this(code, message, null);
    }

    /**
     * Creates the failure.
     *
     * @param code business code, null when only the caller can tell it
     * @param message text for the user, without a credential or the query of an address
     * @param cause cause, may be null
     */
    SourceFailure(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /**
     * Returns the business code.
     *
     * @param fallback code of the operation that failed
     * @return the own code, else the fallback
     */
    String codeOr(String fallback) {
        return code == null ? fallback : code;
    }
}
