/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * Port of manager_server/schemas/instance_schemas.py (CreateInstanceBody).
 *
 * @param clusterId optional; when absent the manager generates a UUID. It becomes the primary key and cannot be
 *     changed afterwards. At most 64 chars
 * @param clusterName instance name, 1..128 chars
 * @param description description, at most 4096 chars
 * @param namespace namespace, at most 64 chars (default {@code default})
 * @param spaceId space id, at most 64 chars (default {@code default})
 * @param createdBy creator, at most 64 chars (default {@code system})
 * @param gatewayHost Gateway host, 1..512 chars
 * @param runtimeHost Runtime host, 1..512 chars
 * @param data free-form data
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CreateInstanceBody(
    @Size(max = 64) String clusterId,
    @NotNull @Size(min = 1, max = 128) String clusterName,
    @Size(max = 4096) String description,
    @Size(max = 64) @JsonDeserialize(using = RejectExplicitNull.class) String namespace,
    @Size(max = 64) @JsonDeserialize(using = RejectExplicitNull.class) String spaceId,
    @Size(max = 64) @JsonDeserialize(using = RejectExplicitNull.class) String createdBy,
    @NotNull @Size(min = 1, max = 512) String gatewayHost,
    @NotNull @Size(min = 1, max = 512) String runtimeHost,
    Map<String, Object> data) {

    /**
     * Applies the pydantic defaults.
     */
    public CreateInstanceBody {
        if (namespace == null) {
            namespace = "default";
        }
        if (spaceId == null) {
            spaceId = "default";
        }
        if (createdBy == null) {
            createdBy = "system";
        }
    }
}
