/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

/**
 * Port of manager_server/security/frame_signer.py.
 *
 * <p>The {@code SignatureProvider} protocol.
 *
 * <p>A signer for config.push frames: an algorithm name, the key version and a raw signing function.
 *
 * @since 2026-12-18
 */
public interface SignatureProvider {
    /**
     * Signature algorithm name, e.g. {@code Ed25519}.
     *
     * @return algorithm (Python attribute {@code alg})
     */
    String alg();

    /**
     * Version of the signing key.
     *
     * @return key version (Python attribute {@code key_version})
     */
    String keyVersion();

    /**
     * Signs raw bytes.
     *
     * @param data data to sign
     * @return signature bytes
     */
    byte[] sign(byte[] data);
}
