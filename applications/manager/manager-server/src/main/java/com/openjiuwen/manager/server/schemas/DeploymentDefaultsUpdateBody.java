/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.constraints.NotNull;

import java.util.Map;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentDefaultsUpdateBody}).
 *
 * <p>Update of default deployment parameters.
 *
 * @param env keys and values to update (masked values {@code ******} are ignored)
 * @since 2026-12-18
 */
public record DeploymentDefaultsUpdateBody(@NotNull @JsonSetter(contentNulls = Nulls.FAIL) Map<String, String> env) {
}
