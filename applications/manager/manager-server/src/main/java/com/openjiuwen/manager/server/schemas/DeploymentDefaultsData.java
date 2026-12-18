/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.Map;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentDefaultsData}).
 *
 * <p>Default deployment parameters.
 *
 * @param env default parameters (password/secret values masked)
 * @param toolVersion deploy tool version
 * @param deployEnabled whether deployment is enabled
 * @param available whether the deployment tooling is available
 * @param unavailableReason why it is unavailable (default empty)
 * @since 2026-12-18
 */
public record DeploymentDefaultsData(
    Map<String, String> env,
    String toolVersion,
    boolean deployEnabled,
    boolean available,
    String unavailableReason) {

    /** Applies the Python defaults for omitted values. */
    public DeploymentDefaultsData {
        unavailableReason = unavailableReason == null ? "" : unavailableReason;
    }
}
