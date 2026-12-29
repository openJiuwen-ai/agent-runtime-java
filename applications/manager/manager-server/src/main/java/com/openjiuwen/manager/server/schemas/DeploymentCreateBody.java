/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentCreateBody}).
 *
 * <p>Request body of the management-plane deployment API.
 *
 * @param action {@code up} = deploy/upgrade (idempotent re-run); {@code down} = uninstall the product plane of the
 *     namespace (default {@code up})
 * @param namespace target namespace (required, 1..63 chars)
 * @param clusterName instance name registered automatically after a successful deployment (required, 1..128 chars)
 * @param clusterId optional cluster primary key used after a successful deployment; a UUID is generated when
 *     omitted. Cannot be changed after creation (max 64 chars)
 * @param deployMode {@code AGENT_RUNTIME_DEPLOY_MODE}: {@code routing} or {@code full} (default {@code full})
 * @param env overrides of default parameters (whitelisted keys: images, replicas, external DB/Redis/OBS, ...)
 * @param envCustomText full {@code .env.custom} text import (parsed as overrides; explicit env wins over the text;
 *     max 32768 chars)
 * @param waitTimeoutSecs pod readiness wait budget passed to deploy.sh (60..14400)
 * @since 2026-12-18
 */
public record DeploymentCreateBody(
    @JsonDeserialize(using = RejectExplicitNull.class)
        @Pattern(regexp = "up|down", message = "Input should be 'up' or 'down'") String action,
    @NotNull @Size(min = 1, max = 63) String namespace,
    @NotNull @Size(min = 1, max = 128) String clusterName,
    @Size(max = 64) String clusterId,
    @JsonDeserialize(using = RejectExplicitNull.class)
        @Pattern(regexp = "routing|full", message = "Input should be 'routing' or 'full'") String deployMode,
    @JsonDeserialize(using = RejectExplicitNull.class) @JsonSetter(contentNulls = Nulls.FAIL) Map<String, String> env,
    @Size(max = 32768) String envCustomText,
    @Min(60) @Max(14400) Integer waitTimeoutSecs) {

    /** Applies the Python defaults for omitted values. */
    public DeploymentCreateBody {
        action = action == null ? "up" : action;
        deployMode = deployMode == null ? "full" : deployMode;
        env = env == null ? new LinkedHashMap<>() : env;
    }
}
