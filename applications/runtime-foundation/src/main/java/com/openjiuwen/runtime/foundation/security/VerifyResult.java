/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Optional;

/**
 * Port of foundation/security/link_auth.py {@code VerifyResult}.
 *
 * @param allowed whether to let the connection through (always {@code true} for off/observe)
 * @param ok whether verification really passed (independent of the mode, for logging/observation)
 * @param reason reason, for troubleshooting
 * @param mode switch state at verification time
 * @param peerFp peer public-key fingerprint (when the signature verified), or {@code null}
 * @param claims parsed claims, or {@code null}
 * @since 2026-12-18
 */
public record VerifyResult(boolean allowed, boolean ok, String reason, AuthMode mode, String peerFp, Claims claims) {
    /**
     * Creates a result without fingerprint and claims.
     *
     * @param allowed allowed
     * @param ok ok
     * @param reason reason
     * @param mode mode
     */
    public VerifyResult(boolean allowed, boolean ok, String reason, AuthMode mode) {
        this(allowed, ok, reason, mode, null, null);
    }

    /**
     * Peer fingerprint as an optional.
     *
     * @return fingerprint
     */
    public Optional<String> peerFingerprint() {
        return Optional.ofNullable(peerFp);
    }

    /**
     * Claims as an optional.
     *
     * @return claims
     */
    public Optional<Claims> claimsIfPresent() {
        return Optional.ofNullable(claims);
    }
}
