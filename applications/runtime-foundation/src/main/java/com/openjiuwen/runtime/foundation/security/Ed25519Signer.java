/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/signing.py {@code Ed25519Signer}: holds the local Ed25519 private
 * key and signs bytes.
 *
 * @since 2026-12-18
 */
public class Ed25519Signer implements ISigner {
    private final byte[] privateRaw;
    private final String keyVersion;

    /**
     * Creates a signer with key version {@code v1}.
     *
     * @param privateRaw raw private key
     */
    public Ed25519Signer(byte[] privateRaw) {
        this(privateRaw, "v1");
    }

    /**
     * Creates a signer.
     *
     * @param privateRaw raw private key
     * @param keyVersion key version
     */
    public Ed25519Signer(byte[] privateRaw, String keyVersion) {
        this.privateRaw = privateRaw.clone();
        this.keyVersion = keyVersion;
    }

    /**
     * Key version.
     *
     * @return key_version
     */
    public String keyVersion() {
        return keyVersion;
    }

    @Override
    public String algorithm() {
        return SignAlgorithm.ED25519.value();
    }

    @Override
    public byte[] sign(byte[] data) {
        return Primitives.ed25519Sign(privateRaw, data);
    }
}
