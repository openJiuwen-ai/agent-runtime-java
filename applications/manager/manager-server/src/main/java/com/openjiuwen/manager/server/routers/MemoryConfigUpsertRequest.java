/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import jakarta.validation.constraints.NotNull;

import java.util.Map;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/memory} (Python class
 * {@code MemoryConfigUpsertRequest}).
 *
 * @param body the memory section; same structure as {@code config.yaml::memory}
 *             (mode / engine / forbidden_memory_definition / external)
 * @since 2026-12-18
 */
public record MemoryConfigUpsertRequest(@NotNull Map<String, Object> body) {
}
