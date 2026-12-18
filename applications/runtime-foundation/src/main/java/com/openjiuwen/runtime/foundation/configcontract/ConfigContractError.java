/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

/**
 * Port of foundation/config_contract/errors.py {@code ConfigContractError}.
 *
 * <p>Config-contract validation failure (the foundation default error type). It is a subclass of
 * {@link IllegalArgumentException}, the Java counterpart of Python's {@code ValueError}.
 *
 * @since 2026-12-18
 */
public class ConfigContractError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message validation message
     */
    public ConfigContractError(String message) {
        super(message);
    }
}
