/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

/**
 * Port of manager_server/security/frame_signer.py.
 *
 * <p>The {@code Ed25519Signer} class.
 *
 * <p>Default signature provider: Ed25519, holding the Manager private key.
 *
 * @since 2026-12-18
 */
public class Ed25519Signer implements SignatureProvider {
    private final byte[] priv;
    private final String keyVersion;

    /**
     * Creates a signer with key version {@code v1}.
     *
     * @param privateRaw 32-byte raw Ed25519 private key
     */
    public Ed25519Signer(byte[] privateRaw) {
        this(privateRaw, "v1");
    }

    /**
     * Creates a signer.
     *
     * @param privateRaw 32-byte raw Ed25519 private key
     * @param keyVersion key version
     */
    public Ed25519Signer(byte[] privateRaw, String keyVersion) {
        this.priv = privateRaw.clone();
        this.keyVersion = keyVersion;
    }

    @Override
    public String alg() {
        return FrameSigner.ALG_ED25519;
    }

    @Override
    public String keyVersion() {
        return keyVersion;
    }

    @Override
    public byte[] sign(byte[] data) {
        return CryptoPrimitives.ed25519Sign(priv, data);
    }
}
