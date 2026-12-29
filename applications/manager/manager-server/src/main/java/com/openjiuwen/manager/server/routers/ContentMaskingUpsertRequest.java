/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Whole content masking configuration (single document, Python class
 * {@code ContentMaskingUpsertRequest}). PUT replaces it completely; DELETE falls back to
 * {@code config.yaml}. Unknown keys are ignored ({@code extra="ignore"}).
 *
 * <p>Jackson binds the body through the setters, not a creator: a missing key keeps the Python
 * default, while an explicit JSON {@code null} on a field whose Python type has no {@code None} is
 * rejected ({@link Nulls#FAIL}, rendered as 422 like pydantic). A record creator cannot express this
 * because Jackson applies the null policy of creator properties to absent keys as well.
 *
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class ContentMaskingUpsertRequest {
    @NotNull
    private Boolean enabled = Boolean.FALSE;

    @NotNull
    @Size(max = 32)
    private List<@NotNull @Valid ContentMaskingRuleRequest> rules = List.of();

    /**
     * Creates a request holding the Python defaults; Jackson fills it through the setters.
     */
    public ContentMaskingUpsertRequest() {
        // Fields keep their defaults until a key is present in the body.
    }

    /**
     * Returns enabled.
     *
     * @return the value
     */
    public Boolean enabled() {
        return enabled;
    }

    /**
     * Sets enabled.
     *
     * @param enabled the value
     */
    @JsonProperty("enabled")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * Returns rules.
     *
     * @return the value
     */
    public List<@NotNull @Valid ContentMaskingRuleRequest> rules() {
        return rules;
    }

    /**
     * Sets rules.
     *
     * @param rules the value
     */
    @JsonProperty("rules")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setRules(List<@NotNull @Valid ContentMaskingRuleRequest> rules) {
        this.rules = rules;
    }
}
