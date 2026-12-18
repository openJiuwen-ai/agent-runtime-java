/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentTaskSummary}).
 *
 * <p>Deployment task list item.
 *
 * @param deploymentId deployment task id
 * @param action {@code up} = deploy; {@code down} = uninstall (default {@code up})
 * @param namespace target namespace
 * @param clusterName instance name
 * @param deployMode deploy mode
 * @param status task status
 * @param phase current phase
 * @param instanceJid registered instance JID
 * @param errorSummary error summary
 * @param createdBy creator
 * @param createdAt creation time (ISO string)
 * @param startedAt start time (ISO string)
 * @param finishedAt finish time (ISO string)
 * @since 2026-12-18
 */
public record DeploymentTaskSummary(
    String deploymentId,
    String action,
    String namespace,
    String clusterName,
    String deployMode,
    String status,
    String phase,
    String instanceJid,
    String errorSummary,
    String createdBy,
    String createdAt,
    String startedAt,
    String finishedAt) {

    /** Applies the Python defaults for omitted values. */
    public DeploymentTaskSummary {
        action = action == null ? "up" : action;
    }
}
