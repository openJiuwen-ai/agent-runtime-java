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
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Port of manager_server/schemas/authz_schemas.py (RoleUserAssignBody).
 *
 * @param userIds user ids, 1..1000
 * @param expiresAt expiry time; null means valid indefinitely (naive input is taken as UTC)
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RoleUserAssignBody(
    @NotNull @Size(min = 1, max = 1000) @JsonSetter(contentNulls = Nulls.FAIL) List<String> userIds,
    @JsonDeserialize(using = CommonSchemas.LenientDateTimeDeserializer.class) OffsetDateTime expiresAt) {
}
