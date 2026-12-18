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
 * <p>The {@code GatewayEncPublicKey} dataclass.
 *
 * <p>An instance Gateway's X25519 encryption public key, submitted during the handshake.
 *
 * @param clusterId instance key
 * @param publicRaw 32-byte raw X25519 public key
 * @param fingerprint SHA-256 hex fingerprint of the public key
 * @since 2026-12-18
 */
public record GatewayEncPublicKey(String clusterId, byte[] publicRaw, String fingerprint) {
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof GatewayEncPublicKey)) {
            return false;
        }
        GatewayEncPublicKey that = (GatewayEncPublicKey) other;
        return Objects.equals(clusterId, that.clusterId) && Arrays.equals(publicRaw, that.publicRaw)
                && Objects.equals(fingerprint, that.fingerprint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(clusterId, Arrays.hashCode(publicRaw), fingerprint);
    }

    @Override
    public String toString() {
        return "GatewayEncPublicKey[clusterId=" + clusterId + ", fingerprint=" + fingerprint + "]";
    }
}
