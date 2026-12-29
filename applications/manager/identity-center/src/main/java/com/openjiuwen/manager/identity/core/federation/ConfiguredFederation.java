/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcTokenVerifier;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationProvider;

import java.util.List;

/**
 * Port of identity_center/core/federation/connections.py.
 *
 * <p>One trusted federation registration assembled from configuration. Nullable components mirror Python
 * {@code None} defaults.
 *
 * @param connection trusted connection
 * @param providerType {@code oidc} or {@code demo}
 * @param provider server-callback provider, {@code null} for browser PKCE connections
 * @param verifier OIDC token verifier, {@code null} for the demo connection
 * @param options OIDC options, {@code null} for the demo connection
 * @param flow {@code server_code} (default) or {@code browser_pkce}
 * @param roleMappings claim-to-role mappings
 */
public record ConfiguredFederation(
        FederationConnection connection,
        String providerType,
        FederationProvider provider,
        OidcTokenVerifier verifier,
        OidcConnectionConfig options,
        String flow,
        List<FederationRoleMapping> roleMappings) {

    /** Default flow. */
    public static final String DEFAULT_FLOW = "server_code";

    /**
     * Applies the Python defaults ({@code flow="server_code"}, {@code role_mappings=()}).
     */
    public ConfiguredFederation {
        flow = flow == null ? DEFAULT_FLOW : flow;
        roleMappings = roleMappings == null ? List.of() : List.copyOf(roleMappings);
    }

    /**
     * Registration without verifier, options and role mappings.
     *
     * @param connection trusted connection
     * @param providerType provider type
     * @param provider provider
     */
    public ConfiguredFederation(FederationConnection connection, String providerType, FederationProvider provider) {
        this(connection, providerType, provider, null, null, DEFAULT_FLOW, List.of());
    }
}
