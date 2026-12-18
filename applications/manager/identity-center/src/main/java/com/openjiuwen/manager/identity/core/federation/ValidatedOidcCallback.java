/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.runtime.service.FederationError;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/core/federation/oidc_provider.py ({@code ValidatedOidcCallback}).
 *
 * <p>Protocol parameters plus server-owned state, after atomic state consumption. Only an instance of this
 * class is accepted by {@link OidcFederationProvider#consumeCallback}.
 *
 * <p>Java-only addition: the foundation {@code FederationAuthenticationResult} is a record and cannot be
 * subclassed by {@link FederationTokenResult} as in Python, so the provider attaches the full token result to
 * this per-request object ({@link #tokenResult()}) for {@link IdentityFederationService} to read after the
 * coordinator returned.
 *
 * @since 2026-12-18
 */
public class ValidatedOidcCallback extends LinkedHashMap<String, String> {
    private static final long serialVersionUID = 1L;

    private final String nonce;
    private final String verifier;
    private final String surface;
    private transient FederationTokenResult tokenResult;

    /**
     * Creates the validated callback.
     *
     * @param parameters callback query parameters
     * @param data consumed login state data
     * @throws FederationError when the nonce or PKCE verifier is missing
     */
    public ValidatedOidcCallback(Map<String, String> parameters, Map<String, ?> data) {
        super(parameters);
        Object rawNonce = data == null ? null : data.get("oidc_nonce");
        Object rawVerifier = data == null ? null : data.get("oidc_verifier");
        Object rawSurface = data == null ? null : data.get("surface");
        boolean invalidNonce = !(rawNonce instanceof String) || ((String) rawNonce).isEmpty();
        if (invalidNonce || !(rawVerifier instanceof String) || ((String) rawVerifier).isEmpty()) {
            throw new FederationError("OIDC login context is invalid");
        }
        this.nonce = (String) rawNonce;
        this.verifier = (String) rawVerifier;
        this.surface = rawSurface instanceof String ? (String) rawSurface : null;
    }

    /**
     * OIDC nonce saved with the login state.
     *
     * @return the nonce
     */
    public String nonce() {
        return nonce;
    }

    /**
     * PKCE code verifier saved with the login state.
     *
     * @return the verifier
     */
    public String verifier() {
        return verifier;
    }

    /**
     * Login surface saved with the login state.
     *
     * @return the surface, or {@code null} when the state holds none
     */
    public String surface() {
        return surface;
    }

    /**
     * Token result attached by the provider after a successful callback.
     *
     * @return the token result, empty before the provider completed
     */
    public Optional<FederationTokenResult> tokenResult() {
        return Optional.ofNullable(tokenResult);
    }

    /**
     * Attaches the token result (called by {@link OidcFederationProvider}).
     *
     * @param result validated token result
     */
    void attachTokenResult(FederationTokenResult result) {
        this.tokenResult = result;
    }

    @Override
    public boolean equals(Object other) {
        return super.equals(other);
    }

    @Override
    public int hashCode() {
        return super.hashCode();
    }
}
