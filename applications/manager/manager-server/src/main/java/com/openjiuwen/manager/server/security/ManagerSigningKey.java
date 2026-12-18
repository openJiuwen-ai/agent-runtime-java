/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * Port of manager_server/security/keys.py.
 *
 * <p>The {@code ManagerSigningKey} dataclass.
 *
 * <p>The Manager's Ed25519 signing key pair loaded from {@code manager_identity}.
 *
 * @param keyVersion key version
 * @param privateRaw 32-byte raw private key (never leaves the Manager)
 * @param publicRaw 32-byte raw public key
 * @param fingerprint SHA-256 hex fingerprint of the public key
 * @since 2026-12-18
 */
public record ManagerSigningKey(String keyVersion, byte[] privateRaw, byte[] publicRaw, String fingerprint) {
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ManagerSigningKey)) {
            return false;
        }
        ManagerSigningKey that = (ManagerSigningKey) other;
        return Objects.equals(keyVersion, that.keyVersion) && Arrays.equals(privateRaw, that.privateRaw)
                && Arrays.equals(publicRaw, that.publicRaw) && Objects.equals(fingerprint, that.fingerprint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(keyVersion, Arrays.hashCode(privateRaw), Arrays.hashCode(publicRaw), fingerprint);
    }

    /**
     * Representation without the private key material.
     *
     * @return text
     */
    @Override
    public String toString() {
        return "ManagerSigningKey[keyVersion=" + keyVersion + ", fingerprint=" + fingerprint + "]";
    }
}
