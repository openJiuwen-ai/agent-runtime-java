/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * Port of identity_center/security/jwt_keys.py ({@code JwtSigningKey} frozen dataclass).
 *
 * <p>The RS256 signing key pair as persisted in table {@code auth_jwt_signing_key}: PKCS#8 private PEM,
 * SubjectPublicKeyInfo public PEM, the key version and the SHA-256 hex fingerprint of the public PEM.
 * Value equality is by content (like the frozen dataclass); {@link #toString()} never prints the private key.
 *
 * @param keyVersion key version (e.g. {@code v1})
 * @param privatePem PKCS#8 private key PEM bytes (UTF-8)
 * @param publicPem SubjectPublicKeyInfo public key PEM bytes (UTF-8)
 * @param fingerprint SHA-256 hex digest of the public PEM
 * @since 2026-12-18
 */
public record JwtSigningKey(String keyVersion, byte[] privatePem, byte[] publicPem, String fingerprint) {
    /**
     * Copies the PEM arrays so the record stays immutable.
     *
     * @param keyVersion key version
     * @param privatePem private key PEM bytes
     * @param publicPem public key PEM bytes
     * @param fingerprint public key fingerprint
     */
    public JwtSigningKey {
        privatePem = privatePem == null ? new byte[0] : privatePem.clone();
        publicPem = publicPem == null ? new byte[0] : publicPem.clone();
    }

    /**
     * Returns a copy of the private key PEM bytes.
     *
     * @return private key PEM bytes
     */
    @Override
    public byte[] privatePem() {
        return privatePem.clone();
    }

    /**
     * Returns a copy of the public key PEM bytes.
     *
     * @return public key PEM bytes
     */
    @Override
    public byte[] publicPem() {
        return publicPem.clone();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof JwtSigningKey)) {
            return false;
        }
        JwtSigningKey that = (JwtSigningKey) other;
        return Objects.equals(keyVersion, that.keyVersion)
                && Arrays.equals(privatePem, that.privatePem)
                && Arrays.equals(publicPem, that.publicPem)
                && Objects.equals(fingerprint, that.fingerprint);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(keyVersion, fingerprint);
        result = 31 * result + Arrays.hashCode(privatePem);
        return 31 * result + Arrays.hashCode(publicPem);
    }

    @Override
    public String toString() {
        return "JwtSigningKey[keyVersion=" + keyVersion + ", fingerprint=" + fingerprint + "]";
    }
}
