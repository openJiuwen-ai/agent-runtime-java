/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/interfaces.py {@code IVerifier}: verifies signatures with a peer public key.
 *
 * @since 2026-12-18
 */
public interface IVerifier {
    /**
     * Algorithm name.
     *
     * @return algorithm
     */
    String algorithm();

    /**
     * Verifies a signature.
     *
     * @param data signed data
     * @param signature signature
     * @return whether the signature is valid
     */
    boolean verify(byte[] data, byte[] signature);
}
