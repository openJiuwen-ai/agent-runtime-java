/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.Optional;

/**
 * Port of service/auth/federation/identity_store.py (FederatedIdentityStore): persistence contract
 * for stable external-to-local identity mappings; resolves validated external identities into
 * stable local principals. Python declares the methods {@code async}; the Java port is blocking.
 *
 * @since 2026-12-18
 */
public abstract class FederatedIdentityStore implements AutoCloseable {
    /**
     * Returns an existing principal or creates its local shadow records.
     *
     * @param connection trusted connection
     * @param identity validated identity
     * @return the principal
     */
    public abstract LocalPrincipal resolveOrCreate(FederationConnection connection, ExternalIdentity identity);

    /**
     * Finds a principal by its stable external identity key.
     *
     * @param connectionId connection id
     * @param issuer issuer
     * @param externalSubject external subject
     * @return the principal, empty when unknown
     */
    public abstract Optional<LocalPrincipal> find(String connectionId, String issuer, String externalSubject);

    /**
     * Releases resources owned by this store.
     */
    @Override
    public abstract void close();

    /**
     * Ensures an identity can only be consumed by its trusted connection.
     *
     * @param connection trusted connection
     * @param identity identity to check
     * @throws FederationBindingError when connection id or issuer differ
     */
    public static void validateBinding(FederationConnection connection, ExternalIdentity identity) {
        if (!identity.connectionId().equals(connection.connectionId())) {
            throw new FederationBindingError("external identity connection_id does not match connection");
        }
        if (!identity.issuer().equals(connection.issuer())) {
            throw new FederationBindingError("external identity issuer does not match trusted issuer");
        }
    }
}
