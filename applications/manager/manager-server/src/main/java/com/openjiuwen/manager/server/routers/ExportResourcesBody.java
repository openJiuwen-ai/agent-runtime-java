/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import java.util.List;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/routers/import_export_routers.py ({@code ExportResourcesBody}).
 *
 * @param resourceIds ids of the resources to export together (1..10000)
 * @since 2026-12-18
 */
public record ExportResourcesBody(
        @NotNull @Size(min = 1, max = 10_000) @JsonSetter(contentNulls = Nulls.FAIL)
            List<@NotNull String> resourceIds) {
}
