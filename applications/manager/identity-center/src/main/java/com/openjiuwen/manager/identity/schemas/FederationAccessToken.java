/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

/**
 * Port of identity_center/schemas/federation_schemas.py {@code FederationAccessToken}.
 *
 * <p>The access token is excluded from {@link #toString()} (Python {@code Field(repr=False)}).
 *
 * @param connectionId federation connection id
 * @param userId local user id
 * @param accessToken upstream access token (never logged)
 * @param tokenType token type, Python default {@code "Bearer"}
 * @since 2026-12-18
 */
public record FederationAccessToken(String connectionId, String userId, String accessToken, String tokenType) {
    /** Python default of {@code token_type}. */
    public static final String DEFAULT_TOKEN_TYPE = "Bearer";

    /**
     * Canonical constructor; applies the {@code token_type} default when absent.
     *
     * @param connectionId connection id
     * @param userId user id
     * @param accessToken access token
     * @param tokenType token type or null for the default
     */
    public FederationAccessToken {
        if (tokenType == null) {
            tokenType = DEFAULT_TOKEN_TYPE;
        }
    }

    /**
     * Creates a token with the default type {@code "Bearer"}.
     *
     * @param connectionId connection id
     * @param userId user id
     * @param accessToken access token
     */
    public FederationAccessToken(String connectionId, String userId, String accessToken) {
        this(connectionId, userId, accessToken, DEFAULT_TOKEN_TYPE);
    }

    @Override
    public String toString() {
        return "FederationAccessToken[connectionId=" + connectionId + ", userId=" + userId + ", tokenType="
                + tokenType + "]";
    }
}
