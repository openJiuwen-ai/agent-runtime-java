/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Port of manager_server/schemas/authz_schemas.py (RoleUpdateBody).
 *
 * <p>Every field is optional; {@code null} means "not changed" (the router reads the attributes directly).
 *
 * @param name role name, 1..128 chars
 * @param description description, at most 512 chars
 * @param scope admin or user
 * @param enabled enabled flag
 * @param permissionIds full replacement of the permission ids, at most 128
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RoleUpdateBody(
    @Size(min = 1, max = 128) String name,
    @Size(max = 512) String description,
    @Pattern(regexp = "admin|user") String scope,
    Boolean enabled,
    @Size(max = 128) @JsonSetter(contentNulls = Nulls.FAIL) List<String> permissionIds) {
}
