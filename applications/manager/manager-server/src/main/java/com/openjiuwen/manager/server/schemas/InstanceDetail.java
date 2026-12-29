/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.Map;

/**
 * Port of manager_server/schemas/instance_schemas.py (InstanceDetail).
 *
 * <p>Python {@code InstanceDetail(InstanceSummary)}; records cannot extend, so the summary components come first
 * (same JSON field order as pydantic) followed by the detail components.
 *
 * @param clusterId cluster id
 * @param clusterName instance name
 * @param namespace namespace
 * @param spaceId space id
 * @param gatewayHost Gateway host
 * @param gatewayStatus Gateway status
 * @param gatewayLastAlive Gateway last heartbeat, may be null
 * @param runtimeHost Runtime host
 * @param runtimeStatus Runtime status
 * @param runtimeLastAlive Runtime last heartbeat, may be null
 * @param createdAt creation timestamp, may be null
 * @param updatedAt update timestamp, may be null
 * @param description description, may be null
 * @param data free-form data, may be null
 * @param createdBy creator
 * @param updatedBy last updater, may be null
 * @since 2026-12-18
 */
public record InstanceDetail(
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
    String updatedAt,
    String description,
    Map<String, Object> data,
    String createdBy,
    String updatedBy) {

    /**
     * Builds a detail from a summary plus the detail-only fields.
     *
     * @param summary summary part
     * @param description description, may be null
     * @param data free-form data, may be null
     * @param createdBy creator
     * @param updatedBy last updater, may be null
     * @return the detail
     */
    public static InstanceDetail of(
        InstanceSummary summary, String description, Map<String, Object> data, String createdBy,
        String updatedBy) {
        return new InstanceDetail(
            summary.clusterId(), summary.clusterName(), summary.namespace(), summary.spaceId(),
            summary.gatewayHost(), summary.gatewayStatus(), summary.gatewayLastAlive(),
            summary.runtimeHost(), summary.runtimeStatus(), summary.runtimeLastAlive(),
            summary.createdAt(), summary.updatedAt(), description, data, createdBy, updatedBy);
    }

    /**
     * Returns the summary part.
     *
     * @return summary view of this detail
     */
    public InstanceSummary toSummary() {
        return new InstanceSummary(
            clusterId, clusterName, namespace, spaceId, gatewayHost, gatewayStatus, gatewayLastAlive,
            runtimeHost, runtimeStatus, runtimeLastAlive, createdAt, updatedAt);
    }
}
