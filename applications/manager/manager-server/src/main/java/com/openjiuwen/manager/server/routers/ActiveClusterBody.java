/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/routers/user_console_routers.py ({@code ActiveClusterBody}).
 *
 * <p>Body of {@code POST /v1/user-console/active-cluster}.
 *
 * @param clusterId selected cluster id, 1..64 chars
 * @since 2026-12-18
 */
public record ActiveClusterBody(@NotNull @Size(min = 1, max = 64) String clusterId) {
}
