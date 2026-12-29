/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Pattern;

import java.time.OffsetDateTime;

/**
 * Port of manager_server/schemas/instance_access_schemas.py (InstanceGrantUpdateBody).
 *
 * <p>Updates a single instance_grant (enabled / login policy / expiry).
 *
 * @param enabled enabled flag, null = unchanged
 * @param loginPolicy allow or deny, null = unchanged
 * @param expiresAt new expiry time, null = unchanged (naive input is taken as UTC)
 * @param clearExpiresAt explicitly clear the expiry (used because {@code expires_at=null} is hard to tell apart
 *     from an absent key in JSON); default false
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record InstanceGrantUpdateBody(
    Boolean enabled,
    @Pattern(regexp = InstanceAccessSchemas.LOGIN_POLICY_REGEX) String loginPolicy,
    @JsonDeserialize(using = CommonSchemas.LenientDateTimeDeserializer.class) OffsetDateTime expiresAt,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean clearExpiresAt) {

    /**
     * Applies the pydantic default of {@code clear_expires_at}.
     */
    public InstanceGrantUpdateBody {
        if (clearExpiresAt == null) {
            clearExpiresAt = Boolean.FALSE;
        }
    }
}
