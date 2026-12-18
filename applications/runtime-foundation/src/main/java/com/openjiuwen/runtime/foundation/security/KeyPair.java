/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * Port of foundation/security/models.py {@code KeyPair}: the local key pair (the private key never
 * leaves this node). Keys are 32-byte raw encodings in memory, base64 text in the database.
 *
 * @param purpose key purpose ({@link KeyPurpose} value)
 * @param algorithm algorithm name
 * @param privateRaw raw private key
 * @param publicRaw raw public key
 * @param fingerprint SHA-256 hex of the public key
 * @param keyVersion key version, default {@code v1}
 * @since 2026-12-18
 */
public record KeyPair(String purpose, String algorithm, byte[] privateRaw, byte[] publicRaw, String fingerprint,
        String keyVersion) {
    /**
     * Creates a key pair with key version {@code v1}.
     *
     * @param purpose purpose
     * @param algorithm algorithm
     * @param privateRaw private key
     * @param publicRaw public key
     * @param fingerprint fingerprint
     */
    public KeyPair(String purpose, String algorithm, byte[] privateRaw, byte[] publicRaw, String fingerprint) {
        this(purpose, algorithm, privateRaw, publicRaw, fingerprint, "v1");
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof KeyPair)) {
            return false;
        }
        KeyPair that = (KeyPair) other;
        return Objects.equals(purpose, that.purpose) && Objects.equals(algorithm, that.algorithm)
                && Arrays.equals(privateRaw, that.privateRaw) && Arrays.equals(publicRaw, that.publicRaw)
                && Objects.equals(fingerprint, that.fingerprint) && Objects.equals(keyVersion, that.keyVersion);
    }

    @Override
    public int hashCode() {
        return Objects.hash(purpose, algorithm, Arrays.hashCode(privateRaw), Arrays.hashCode(publicRaw), fingerprint,
                keyVersion);
    }

    @Override
    public String toString() {
        // The private key is deliberately omitted so the record can be logged safely.
        return "KeyPair(purpose=" + purpose + ", algorithm=" + algorithm + ", fingerprint=" + fingerprint
                + ", key_version=" + keyVersion + ")";
    }
}
