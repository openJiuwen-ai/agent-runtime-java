/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import java.util.Objects;
import java.util.function.Function;

/**
 * Port of foundation/config_contract/errors.py (module-level functions).
 *
 * <p>Shared error type and injectable error factory for config-contract validation. The two images have
 * different error contracts for "validation failed":
 * <ul>
 *   <li>Manager: only needs the message text (the router layer maps it to 400) and uses the default
 *   {@link ConfigContractError} (an {@link IllegalArgumentException}).</li>
 *   <li>Agent Runtime: requires the existing {@code agent_runtime.errors.InvalidParams} (business error code
 *   {@code VALIDATION}, HTTP 400), injected by the agent runtime compatibility layer through
 *   {@link #setErrorFactory(Class, Function)}.</li>
 * </ul>
 * {@link #fail(String)} reads the current factory at call time, so initialisation order does not matter.
 *
 * @since 2026-12-18
 */
public final class Errors {
    private static volatile Function<String, ? extends RuntimeException> errorFactory = ConfigContractError::new;
    private static volatile Class<? extends RuntimeException> errorType = ConfigContractError.class;

    private Errors() {
    }

    /**
     * Replaces the exception type raised on validation failure (the runtime compatibility layer injects
     * {@code InvalidParams}).
     *
     * @param type exception class produced by the factory (used by {@link #isContractError(Throwable)})
     * @param factory creates the exception from the message
     * @param <T> exception type
     */
    public static <T extends RuntimeException> void setErrorFactory(Class<T> type, Function<String, T> factory) {
        errorType = Objects.requireNonNull(type, "type");
        errorFactory = Objects.requireNonNull(factory, "factory");
    }

    /**
     * Restores the default {@link ConfigContractError} factory.
     */
    public static void resetErrorFactory() {
        setErrorFactory(ConfigContractError.class, ConfigContractError::new);
    }

    /**
     * Returns the active error factory.
     *
     * @return factory creating the validation exception from a message
     */
    public static Function<String, ? extends RuntimeException> errorFactory() {
        return errorFactory;
    }

    /**
     * Raises the currently active validation exception.
     *
     * <p>Declared to return the exception so callers can write {@code throw Errors.fail(...)} and keep the
     * compiler's flow analysis; it never returns normally.
     *
     * @param message validation message
     * @return never returns
     */
    public static RuntimeException fail(String message) {
        throw errorFactory.apply(message);
    }

    /**
     * Tells whether an exception comes from this package's validation (also for an injected custom type).
     *
     * @param exc any throwable
     * @return true when the exception is a config-contract validation error
     */
    public static boolean isContractError(Throwable exc) {
        if (exc instanceof ConfigContractError) {
            return true;
        }
        return errorType.isInstance(exc);
    }
}
