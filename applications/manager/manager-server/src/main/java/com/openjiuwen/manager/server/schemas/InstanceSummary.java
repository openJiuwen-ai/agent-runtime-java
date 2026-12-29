/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

/**
 * Port of manager_server/schemas/instance_schemas.py (InstanceSummary).
 *
 * <p>List item view of an instance; nullable fields are serialized as {@code null}.
 *
 * @param clusterId cluster id
 * @param clusterName instance name
 * @param namespace namespace
 * @param spaceId space id
 * @param gatewayHost Gateway host
 * @param gatewayStatus Gateway status
 * @param gatewayLastAlive Gateway last heartbeat (ISO string), may be null
 * @param runtimeHost Runtime host
 * @param runtimeStatus Runtime status
 * @param runtimeLastAlive Runtime last heartbeat (ISO string), may be null
 * @param createdAt creation timestamp, may be null
 * @param updatedAt update timestamp, may be null
 * @since 2026-12-18
 */
public record InstanceSummary(
    String clusterId,
    String clusterName,
    String namespace,
    String spaceId,
    String gatewayHost,
    String gatewayStatus,
    String gatewayLastAlive,
    String runtimeHost,
    String runtimeStatus,
    String runtimeLastAlive,
    String createdAt,
    String updatedAt) {
}
