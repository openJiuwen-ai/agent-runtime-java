/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Port of service/auth/federation/domain.py (LocalPrincipal): the stable local identity consumed
 * by authorization and business handlers. Immutable.
 *
 * @param userId local user id
 * @param organizationId local organization id
 * @param displayName display name
 * @param email email or {@code null}
 * @param roles roles (required, may be empty)
 * @param authSource authentication source ({@code federated} by default)
 * @since 2026-12-18
 */
public record LocalPrincipal(
    @JsonProperty("user_id") String userId,
    @JsonProperty("organization_id") String organizationId,
    @JsonProperty("display_name") String displayName,
    @JsonProperty("email") String email,
    @JsonProperty("roles") List<String> roles,
    @JsonProperty("auth_source") String authSource) {

    /** Default authentication source. */
    public static final String DEFAULT_AUTH_SOURCE = "federated";

    /**
     * Validating constructor.
     *
     * @throws IllegalArgumentException when a required field is missing or empty
     */
    public LocalPrincipal {
        FederationModels.requireText("LocalPrincipal", "user_id", userId);
        FederationModels.requireText("LocalPrincipal", "organization_id", organizationId);
        FederationModels.requireText("LocalPrincipal", "display_name", displayName);
        if (roles == null) {
            throw new IllegalArgumentException("1 validation error for LocalPrincipal\nroles\n  Field required");
        }
        roles = List.copyOf(roles);
        FederationModels.requireText("LocalPrincipal", "auth_source", authSource);
    }

    /**
     * Principal with auth source {@code federated}.
     *
     * @param userId local user id
     * @param organizationId local organization id
     * @param displayName display name
     * @param email email or {@code null}
     * @param roles roles
     */
    public LocalPrincipal(String userId, String organizationId, String displayName, String email, List<String> roles) {
        this(userId, organizationId, displayName, email, roles, DEFAULT_AUTH_SOURCE);
    }
}
