/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Port of manager_server/schemas/instance_access_schemas.py (InstanceBindBody).
 *
 * <p>Binds a batch of users/organizations to an instance ({@code cluster_id} comes from the path).
 *
 * @param ids user or organization ids, 1..1000
 * @param loginPolicy allow or deny (default allow)
 * @param expiresAt expiry time, optional (naive input is taken as UTC)
 * @param enabled enabled flag (default true)
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record InstanceBindBody(
    @NotNull @Size(min = 1, max = 1000) @JsonSetter(contentNulls = Nulls.FAIL) List<String> ids,
    @JsonDeserialize(using = RejectExplicitNull.class) @Pattern(regexp = InstanceAccessSchemas.LOGIN_POLICY_REGEX)
        String loginPolicy,
    @JsonDeserialize(using = CommonSchemas.LenientDateTimeDeserializer.class) OffsetDateTime expiresAt,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean enabled) {

    /**
     * Applies the pydantic defaults.
     */
    public InstanceBindBody {
        if (loginPolicy == null) {
            loginPolicy = InstanceAccessSchemas.LOGIN_POLICY_ALLOW;
        }
        if (enabled == null) {
            enabled = Boolean.TRUE;
        }
    }
}
