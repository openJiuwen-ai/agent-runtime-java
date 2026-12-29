/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

/**
 * Port of identity_center/schemas/auth_schemas.py {@code TokenResponse}.
 *
 * <p>Standard OAuth2 token response (returned by /token and /refresh).
 *
 * @param accessToken access token (JWT)
 * @param tokenType token type, Python default {@code "bearer"}
 * @param expiresIn access token lifetime in seconds
 * @param refreshToken refresh token
 * @since 2026-12-18
 */
public record TokenResponse(String accessToken, String tokenType, long expiresIn, String refreshToken) {
    /** Python default of {@code token_type}. */
    public static final String DEFAULT_TOKEN_TYPE = "bearer";

    /**
     * Canonical constructor; applies the {@code token_type} default when absent.
     *
     * @param accessToken access token
     * @param tokenType token type or null for the default
     * @param expiresIn lifetime in seconds
     * @param refreshToken refresh token
     */
    public TokenResponse {
        if (tokenType == null) {
            tokenType = DEFAULT_TOKEN_TYPE;
        }
    }

    /**
     * Creates a response with the default token type {@code "bearer"}.
     *
     * @param accessToken access token
     * @param expiresIn lifetime in seconds
     * @param refreshToken refresh token
     */
    public TokenResponse(String accessToken, long expiresIn, String refreshToken) {
        this(accessToken, DEFAULT_TOKEN_TYPE, expiresIn, refreshToken);
    }
}
