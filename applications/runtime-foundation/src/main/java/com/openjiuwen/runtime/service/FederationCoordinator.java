/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Port of service/auth/federation/coordinator.py (FederationCoordinator): coordinates trusted
 * connections, a provider and an identity store for one federated identity provider.
 *
 * <p>OAuth2 authorization state, HTTP redirects, callback parsing and token issuance stay in the
 * host application. This class only validates connection boundaries and orchestrates the
 * protocol-neutral provider/store operations. (The Python constructor also rejects providers and
 * stores whose methods are not {@code async def}; the Java type system makes that check moot.)
 *
 * @since 2026-12-18
 */
public class FederationCoordinator {
    private final FederationProvider provider;

    private final FederatedIdentityStore identityStore;

    private final Map<String, FederationConnection> connections;

    /**
     * Creates the coordinator.
     *
     * @param provider federation provider
     * @param identityStore identity store
     * @param connections trusted connections keyed by connection id (registration order kept)
     * @throws FederationError when a mapping key (stripped) differs from its connection_id
     */
    public FederationCoordinator(
        FederationProvider provider, FederatedIdentityStore identityStore,
        Map<String, FederationConnection> connections) {
        Objects.requireNonNull(provider, "federation provider");
        Objects.requireNonNull(identityStore, "federated identity store");
        Map<String, FederationConnection> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, FederationConnection> entry : connections.entrySet()) {
            String connectionKey = String.valueOf(entry.getKey()).strip();
            if (!connectionKey.equals(entry.getValue().connectionId())) {
                throw new FederationError("federation connection mapping key must match connection_id");
            }
            normalized.put(connectionKey, entry.getValue());
        }
        this.provider = provider;
        this.identityStore = identityStore;
        this.connections = normalized;
    }

    /**
     * Configured trusted connections in registration order.
     *
     * @return the connections
     */
    public List<FederationConnection> connections() {
        return List.copyOf(new ArrayList<>(connections.values()));
    }

    /**
     * Returns a trusted connection or raises a stable federation error.
     *
     * @param connectionId connection id (stripped)
     * @return the connection
     * @throws UnknownFederationConnection when unknown
     */
    public FederationConnection requireConnection(String connectionId) {
        String normalized = connectionId == null ? "" : connectionId.strip();
        FederationConnection connection = connections.get(normalized);
        if (connection == null) {
            throw new UnknownFederationConnection(
                "unknown federation connection: " + (normalized.isEmpty() ? "<empty>" : normalized));
        }
        return connection;
    }

    /**
     * Starts upstream authentication for a trusted connection.
     *
     * @param connectionId connection id
     * @param authorizationRequestId local authorization request id (stripped)
     * @return the login URL
     * @throws FederationError for an empty request id or an empty login URL
     */
    public String beginLogin(String connectionId, String authorizationRequestId) {
        String requestId = authorizationRequestId == null ? "" : authorizationRequestId.strip();
        if (requestId.isEmpty()) {
            throw new FederationError("authorization_request_id must not be empty");
        }
        FederationConnection connection = requireConnection(connectionId);
        String loginUrl = provider.beginLogin(connection, requestId);
        if (loginUrl == null || loginUrl.strip().isEmpty()) {
            throw new FederationError("federation provider returned an empty login URL");
        }
        return loginUrl;
    }

    /**
     * Validates a provider callback without creating local identity records.
     *
     * @param connectionId connection id
     * @param parameters callback parameters
     * @return the authentication result
     * @throws FederationError for an invalid result; {@link FederationBindingError} for an
     *                         identity not bound to the connection
     */
    public FederationAuthenticationResult consumeCallback(String connectionId, Map<String, String> parameters) {
        FederationConnection connection = requireConnection(connectionId);
        FederationAuthenticationResult result = provider.consumeCallback(connection, parameters);
        if (result == null || result.identity() == null) {
            throw new FederationError("federation provider returned an invalid authentication result");
        }
        if (result.authorizationRequestId() == null || result.authorizationRequestId().strip().isEmpty()) {
            throw new FederationError("federation provider returned an empty authorization_request_id");
        }
        FederatedIdentityStore.validateBinding(connection, result.identity());
        return result;
    }

    /**
     * Resolves a validated identity into a stable local principal.
     *
     * @param connectionId connection id
     * @param identity validated identity
     * @return the principal
     * @throws FederationBindingError when the identity or the principal's organization do not
     *                                match the connection
     */
    public LocalPrincipal resolveOrCreate(String connectionId, ExternalIdentity identity) {
        FederationConnection connection = requireConnection(connectionId);
        FederatedIdentityStore.validateBinding(connection, identity);
        LocalPrincipal principal = identityStore.resolveOrCreate(connection, identity);
        if (principal == null) {
            throw new FederationError("federated identity store returned an invalid local principal");
        }
        if (!principal.organizationId().equals(connection.organizationId())) {
            throw new FederationBindingError("local principal organization_id does not match connection");
        }
        return principal;
    }

    /**
     * Closes the configured identity store.
     */
    public void close() {
        identityStore.close();
    }
}
