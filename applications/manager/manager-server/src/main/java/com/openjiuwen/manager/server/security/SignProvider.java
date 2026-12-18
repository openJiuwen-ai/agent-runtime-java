/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Port of manager_server/security/sign_provider.py.
 *
 * <p>Manager signature provider: holds the Ed25519 private key loaded from {@code manager_identity} at
 * startup. The Python module-level globals become the state of this singleton bean.
 *
 * @since 2026-12-18
 */
@Component
public class SignProvider {
    /** Key and signer are swapped together so readers never see a mismatched pair. */
    private volatile State state = new State(null, null);

    private record State(ManagerSigningKey key, SignatureProvider signer) {
    }

    /**
     * Installs the signature provider at startup (after the key was loaded or generated).
     *
     * @param key signing key, or {@code null} to clear it
     */
    public void setManagerSigningKey(ManagerSigningKey key) {
        state = new State(key, key == null ? null : new Ed25519Signer(key.privateRaw(), key.keyVersion()));
    }

    /**
     * Returns the current signature provider.
     *
     * @return the provider; empty when not initialised
     */
    public Optional<SignatureProvider> getConfigSignatureProvider() {
        return Optional.ofNullable(state.signer());
    }

    /**
     * Returns the current Manager signing key (public key, version, fingerprint), used to distribute the
     * public key during the handshake.
     *
     * @return the key; empty when not initialised
     */
    public Optional<ManagerSigningKey> getManagerSigningKey() {
        return Optional.ofNullable(state.key());
    }
}
