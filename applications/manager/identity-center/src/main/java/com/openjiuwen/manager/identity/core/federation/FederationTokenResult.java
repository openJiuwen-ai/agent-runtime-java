/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/core/federation/contracts.py.
 *
 * <p>Protocol-neutral optional access-token handoff for callback providers. In Python this dataclass extends
 * {@code FederationAuthenticationResult}; the Java foundation type is a (final) record, so this record carries the
 * same two fields plus the token data and converts with {@link #toAuthenticationResult()}.
 *
 * @param authorizationRequestId local authorization request id
 * @param identity validated external identity
 * @param tokenBundle token endpoint response (never printed by {@link #toString()})
 * @param accessExpiresAt access-token {@code exp} claim, or {@code null}
 * @param externalSid upstream session id ({@code sid} claim), or {@code null}
 */
public record FederationTokenResult(
        String authorizationRequestId,
        ExternalIdentity identity,
        Map<String, Object> tokenBundle,
        Long accessExpiresAt,
        String externalSid) {

    /**
     * Copies the token bundle defensively.
     */
    public FederationTokenResult {
        tokenBundle = tokenBundle == null
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tokenBundle));
    }

    /**
     * Result without expiry and session id (the Python defaults).
     *
     * @param authorizationRequestId local authorization request id
     * @param identity validated external identity
     * @param tokenBundle token endpoint response
     */
    public FederationTokenResult(String authorizationRequestId, ExternalIdentity identity,
            Map<String, Object> tokenBundle) {
        this(authorizationRequestId, identity, tokenBundle, null, null);
    }

    /**
     * Returns the protocol-neutral authentication result this token result extends in Python.
     *
     * @return the authentication result
     */
    public FederationAuthenticationResult toAuthenticationResult() {
        return new FederationAuthenticationResult(authorizationRequestId, identity);
    }

    /**
     * Returns the access-token expiry, if known.
     *
     * @return expiry in epoch seconds
     */
    public Optional<Long> accessExpiresAtValue() {
        return Optional.ofNullable(accessExpiresAt);
    }

    /**
     * Mirrors {@code field(repr=False)}: the token bundle never appears in logs.
     *
     * @return string form without tokens
     */
    @Override
    public String toString() {
        return "FederationTokenResult[authorizationRequestId=" + authorizationRequestId + ", identity=" + identity
                + ", accessExpiresAt=" + accessExpiresAt + ", externalSid=" + externalSid + "]";
    }
}
