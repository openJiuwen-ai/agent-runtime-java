/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Port of manager_server/schemas/instance_access_schemas.py (InstanceUnbindBody).
 *
 * <p>Unbinds a batch of users/organizations from an instance.
 *
 * @param ids user or organization ids, 1..1000
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record InstanceUnbindBody(@NotNull @Size(min = 1, max = 1000) @JsonSetter(contentNulls = Nulls.FAIL)
        List<String> ids) {
}
