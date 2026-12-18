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

import java.util.List;

/**
 * Port of manager_server/schemas/authz_schemas.py (RoleCreateBody).
 *
 * @param roleId role ID: ASCII letters, digits, underscore, hyphen; at most 64 chars
 * @param name role name, 1..128 chars
 * @param description description, at most 512 chars
 * @param scope admin or user (default admin)
 * @param permissionIds permission ids, at most 128 (default empty)
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RoleCreateBody(
    @NotNull @Size(min = 1, max = 64) @Pattern(regexp = "^[A-Za-z0-9_-]+$") String roleId,
    @NotNull @Size(min = 1, max = 128) String name,
    @Size(max = 512) String description,
    @JsonDeserialize(using = RejectExplicitNull.class) @Pattern(regexp = "admin|user") String scope,
    @Size(max = 128) @JsonDeserialize(using = RejectExplicitNull.class) @JsonSetter(contentNulls = Nulls.FAIL)
        List<String> permissionIds) {

    /**
     * Applies the pydantic defaults.
     */
    public RoleCreateBody {
        if (scope == null) {
            scope = "admin";
        }
        permissionIds = permissionIds == null ? List.of() : permissionIds;
    }
}
