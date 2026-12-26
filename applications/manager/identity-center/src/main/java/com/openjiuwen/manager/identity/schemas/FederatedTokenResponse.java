/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

/**
 * Port of identity_center/schemas/federation_schemas.py {@code FederatedTokenResponse}.
 *
 * <p>Python subclasses {@code TokenResponse}; Java records cannot extend, so the inherited fields are repeated in
 * the same order (access_token, token_type, expires_in, refresh_token) followed by the federation fields.
 *
 * @param accessToken access token (JWT)
 * @param tokenType token type, Python default {@code "bearer"}
 * @param expiresIn access token lifetime in seconds
 * @param refreshToken refresh token
 * @param federation upstream federation access token, or null
 * @param federationExpiresAt upstream token expiry (epoch seconds), or null
 * @since 2026-12-18
 */
public record FederatedTokenResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        String refreshToken,
        FederationAccessToken federation,
        Long federationExpiresAt) {
    /**
     * Canonical constructor; applies the {@code token_type} default when absent.
     *
     * @param accessToken access token
     * @param tokenType token type or null for the default
     * @param expiresIn lifetime in seconds
     * @param refreshToken refresh token
     * @param federation federation token or null
     * @param federationExpiresAt federation expiry or null
     */
    public FederatedTokenResponse {
        if (tokenType == null) {
            tokenType = TokenResponse.DEFAULT_TOKEN_TYPE;
        }
    }
}
