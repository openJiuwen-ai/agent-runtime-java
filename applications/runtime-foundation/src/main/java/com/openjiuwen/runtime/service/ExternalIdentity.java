/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Port of service/auth/federation/domain.py (ExternalIdentity): the normalized identity returned
 * after an external protocol has been validated. Immutable.
 *
 * @param connectionId connection id
 * @param issuer issuer
 * @param externalSubject stable subject at the issuer
 * @param displayName display name
 * @param email email or {@code null}
 * @param attributes free-form attributes (insertion order kept, never {@code null})
 * @since 2026-12-18
 */
public record ExternalIdentity(
    @JsonProperty("connection_id") String connectionId,
    @JsonProperty("issuer") String issuer,
    @JsonProperty("external_subject") String externalSubject,
    @JsonProperty("display_name") String displayName,
    @JsonProperty("email") String email,
    @JsonProperty("attributes") Map<String, Object> attributes) {

    /**
     * Validating constructor.
     *
     * @throws IllegalArgumentException when a required field is missing or empty
     */
    public ExternalIdentity {
        FederationModels.requireText("ExternalIdentity", "connection_id", connectionId);
        FederationModels.requireText("ExternalIdentity", "issuer", issuer);
        FederationModels.requireText("ExternalIdentity", "external_subject", externalSubject);
        FederationModels.requireText("ExternalIdentity", "display_name", displayName);
        attributes = attributes == null
            ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    /**
     * Identity without email and attributes.
     *
     * @param connectionId connection id
     * @param issuer issuer
     * @param externalSubject subject
     * @param displayName display name
     */
    public ExternalIdentity(String connectionId, String issuer, String externalSubject, String displayName) {
        this(connectionId, issuer, externalSubject, displayName, null, null);
    }
}
