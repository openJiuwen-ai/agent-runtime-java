/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.Map;

/**
 * Port of service/auth/federation/provider.py (FederationProvider): the boundary around an
 * external identity protocol; validates the upstream protocol and returns a normalized external
 * identity. Python declares the methods {@code async}; the Java port is blocking.
 *
 * @since 2026-12-18
 */
public abstract class FederationProvider {
    /**
     * Returns the upstream login URL for one authorization request.
     *
     * @param connection trusted connection
     * @param authorizationRequestId local authorization request id
     * @return the login URL
     */
    public abstract String beginLogin(FederationConnection connection, String authorizationRequestId);

    /**
     * Validates an upstream callback and normalizes its trusted identity.
     *
     * @param connection trusted connection
     * @param parameters callback parameters
     * @return the authentication result
     */
    public abstract FederationAuthenticationResult consumeCallback(
        FederationConnection connection, Map<String, String> parameters);
}
