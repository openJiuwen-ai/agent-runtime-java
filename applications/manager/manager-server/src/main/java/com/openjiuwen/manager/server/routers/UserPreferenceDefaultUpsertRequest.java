/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/user-preference-default}
 * (Python class {@code UserPreferenceDefaultUpsertRequest}). A mutable class instead of a record
 * because the handler needs Pydantic's {@code exclude_unset} semantics for {@code extras}:
 * key absent = do not overwrite; explicit {@code null} = clear; object = overwrite.
 *
 * @since 2026-12-18
 */
public final class UserPreferenceDefaultUpsertRequest {
    @NotNull
    @Size(min = 2, max = 8)
    private String preferredLanguage;

    private Map<String, Object> extras;

    private boolean extrasSet;

    /**
     * Creates an empty request; Jackson fills it through the setters.
     */
    public UserPreferenceDefaultUpsertRequest() {
        // Jackson binds the fields through the annotated setters.
    }

    /**
     * Returns the default preferred language.
     *
     * @return the language code, 2 to 8 characters
     */
    public String getPreferredLanguage() {
        return preferredLanguage;
    }

    /**
     * Sets the default preferred language.
     *
     * @param preferredLanguage the language code
     */
    @JsonProperty("preferred_language")
    public void setPreferredLanguage(String preferredLanguage) {
        this.preferredLanguage = preferredLanguage;
    }

    /**
     * Returns the extras object (may be {@code null} when cleared or not sent).
     *
     * @return the extras, or {@code null}
     */
    public Map<String, Object> getExtras() {
        return extras;
    }

    /**
     * Sets the extras and records that the key was present in the request.
     *
     * @param extras the extras object, or {@code null} to clear it
     */
    @JsonProperty("extras")
    public void setExtras(Map<String, Object> extras) {
        this.extras = extras;
        this.extrasSet = true;
    }

    /**
     * Tells whether {@code extras} was present in the request body (even as {@code null}).
     *
     * @return {@code true} when the key was sent
     */
    @JsonIgnore
    public boolean isExtrasSet() {
        return extrasSet;
    }
}
