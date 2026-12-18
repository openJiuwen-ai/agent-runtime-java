/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/signing.py {@code Ed25519Verifier}: holds a peer Ed25519 public key and
 * verifies signatures (any failure returns {@code false}, fail-closed).
 *
 * @since 2026-12-18
 */
public class Ed25519Verifier implements IVerifier {
    private final byte[] publicRaw;

    /**
     * Creates a verifier.
     *
     * @param publicRaw raw public key
     */
    public Ed25519Verifier(byte[] publicRaw) {
        this.publicRaw = publicRaw.clone();
    }

    @Override
    public String algorithm() {
        return SignAlgorithm.ED25519.value();
    }

    @Override
    public boolean verify(byte[] data, byte[] signature) {
        return Primitives.ed25519Verify(publicRaw, data, signature);
    }
}
