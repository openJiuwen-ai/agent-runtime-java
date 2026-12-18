/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Port of service/auth/federation/domain.py (FederationConnection): a trusted external identity
 * connection bound to one local organization. Immutable; every field is a non-empty string.
 *
 * @param connectionId connection id
 * @param issuer trusted issuer
 * @param organizationId local organization id
 * @param organizationName local organization name
 * @param defaultRole role given to new principals ({@code member} by default)
 * @since 2026-12-18
 */
public record FederationConnection(
    @JsonProperty("connection_id") String connectionId,
    @JsonProperty("issuer") String issuer,
    @JsonProperty("organization_id") String organizationId,
    @JsonProperty("organization_name") String organizationName,
    @JsonProperty("default_role") String defaultRole) {

    /** Default role. */
    public static final String DEFAULT_ROLE = "member";

    /**
     * Validating constructor.
     *
     * @throws IllegalArgumentException when a field is missing or empty
     */
    public FederationConnection {
        FederationModels.requireText("FederationConnection", "connection_id", connectionId);
        FederationModels.requireText("FederationConnection", "issuer", issuer);
        FederationModels.requireText("FederationConnection", "organization_id", organizationId);
        FederationModels.requireText("FederationConnection", "organization_name", organizationName);
        FederationModels.requireText("FederationConnection", "default_role", defaultRole);
    }

    /**
     * Connection with the default role {@code member}.
     *
     * @param connectionId connection id
     * @param issuer trusted issuer
     * @param organizationId local organization id
     * @param organizationName local organization name
     */
    public FederationConnection(String connectionId, String issuer, String organizationId, String organizationName) {
        this(connectionId, issuer, organizationId, organizationName, DEFAULT_ROLE);
    }
}
