/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Port of manager_server/schemas/authz_schemas.py (RoleUsersBody).
 *
 * @param userIds user ids, at most 10000 (default empty)
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RoleUsersBody(@Size(max = 10_000) @JsonDeserialize(using = RejectExplicitNull.class)
        @JsonSetter(contentNulls = Nulls.FAIL) List<String> userIds) {

    /**
     * Applies the pydantic default (empty list).
     */
    public RoleUsersBody {
        userIds = userIds == null ? List.of() : userIds;
    }
}
