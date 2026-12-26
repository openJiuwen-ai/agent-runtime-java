/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of the module-level functions of foundation/security/signing.py.
 *
 * @since 2026-12-18
 */
public final class Signing {
    private Signing() {
    }

    /**
     * Builds a signer from the local key pair.
     *
     * @param keypair local key pair
     * @return signer
     */
    public static ISigner makeSigner(KeyPair keypair) {
        return new Ed25519Signer(keypair.privateRaw(), keypair.keyVersion());
    }

    /**
     * Builds a verifier from a peer public key.
     *
     * @param publicRaw raw public key
     * @return verifier
     */
    public static IVerifier makeVerifier(byte[] publicRaw) {
        return new Ed25519Verifier(publicRaw);
    }
}
