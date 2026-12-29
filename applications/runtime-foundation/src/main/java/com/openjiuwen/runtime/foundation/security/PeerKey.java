/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * Port of foundation/security/models.py {@code PeerKey}: a peer public key recorded during the
 * handshake and persisted.
 *
 * @param peerId peer id
 * @param purpose key purpose
 * @param algorithm algorithm
 * @param publicRaw raw public key
 * @param fingerprint SHA-256 hex of the public key
 * @param keyVersion key version, default {@code v1}
 * @since 2026-12-18
 */
public record PeerKey(String peerId, String purpose, String algorithm, byte[] publicRaw, String fingerprint,
        String keyVersion) {
    /**
     * Creates a peer key with key version {@code v1}.
     *
     * @param peerId peer id
     * @param purpose purpose
     * @param algorithm algorithm
     * @param publicRaw public key
     * @param fingerprint fingerprint
     */
    public PeerKey(String peerId, String purpose, String algorithm, byte[] publicRaw, String fingerprint) {
        this(peerId, purpose, algorithm, publicRaw, fingerprint, "v1");
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof PeerKey)) {
            return false;
        }
        PeerKey that = (PeerKey) other;
        return Objects.equals(peerId, that.peerId) && Objects.equals(purpose, that.purpose)
                && Objects.equals(algorithm, that.algorithm) && Arrays.equals(publicRaw, that.publicRaw)
                && Objects.equals(fingerprint, that.fingerprint) && Objects.equals(keyVersion, that.keyVersion);
    }

    @Override
    public int hashCode() {
        return Objects.hash(peerId, purpose, algorithm, Arrays.hashCode(publicRaw), fingerprint, keyVersion);
    }

    @Override
    public String toString() {
        return "PeerKey(peer_id=" + peerId + ", purpose=" + purpose + ", algorithm=" + algorithm + ", fingerprint="
                + fingerprint + ", key_version=" + keyVersion + ")";
    }
}
