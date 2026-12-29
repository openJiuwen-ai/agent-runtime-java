/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * Port of manager_server/schemas/application_config_schemas.py (LogMaskingRuleCreateBody).
 *
 * <p>Create request of a log masking rule. {@code priority} is a {@link Long} so that values outside the
 * signed INT32 range reach validation (422) instead of failing JSON parsing.
 *
 * @param ruleName rule name, at most 128 chars
 * @param description description, at most 512 chars
 * @param pattern regular expression, non-empty
 * @param replacement replacement text, at most 64 chars
 * @param priority priority within INT32 (default 0)
 * @param withFingerprint append a fingerprint to the replacement (default false)
 * @param enabled whether the rule is enabled (default true)
 * @param data free-form extra data
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LogMaskingRuleCreateBody(
    @NotNull @Size(max = 128) String ruleName,
    @Size(max = 512) String description,
    @NotNull @Size(min = 1) String pattern,
    @Size(max = 64) String replacement,
    @Min(CommonSchemas.INT32_MIN) @Max(CommonSchemas.INT32_MAX) @JsonDeserialize(using = RejectExplicitNull.class)
        Long priority,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean withFingerprint,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean enabled,
    Map<String, Object> data) {

    /**
     * Applies the pydantic defaults.
     */
    public LogMaskingRuleCreateBody {
        if (priority == null) {
            priority = 0L;
        }
        if (withFingerprint == null) {
            withFingerprint = Boolean.FALSE;
        }
        if (enabled == null) {
            enabled = Boolean.TRUE;
        }
    }
}
