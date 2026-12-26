/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

/**
 * A business failure of an enterprise capability, with the code the gateway and the web console expect.
 *
 * <p>The entry types of the {@code harness.enterprise} package translate the failures of the implementation
 * packages into this one, so that a caller above the entry — the server module — never needs to name an
 * implementation type.
 *
 * @since 2026-12-23
 */
public class EnterpriseCapabilityException extends RuntimeException {

    private final String code;

    /**
     * Creates the failure.
     *
     * @param code the error code, such as {@code BAD_REQUEST}, {@code NOT_FOUND} or {@code FORBIDDEN}
     * @param message the message
     */
    public EnterpriseCapabilityException(String code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * Returns the error code the response carries.
     *
     * @return the error code the response carries
     */
    public String code() {
        return code;
    }
}
