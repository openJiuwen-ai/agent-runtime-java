/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentTaskDetail}).
 *
 * <p>Deployment task detail. Extends {@link DeploymentTaskSummary} in Python; records cannot inherit, so the
 * summary fields are repeated in the same order. {@code defaults_snapshot} is never exposed (it would leak
 * passwords).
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
 * @param progress component timeline and phase states (default empty)
 * @param params task parameters (default empty)
 * @param toolVersion deploy tool version
 * @param exitCode deploy script exit code
 * @param cancelRequested whether cancellation was requested (default false)
 * @since 2026-12-18
 */
public record DeploymentTaskDetail(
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
    String finishedAt,
    Map<String, Object> progress,
    Map<String, Object> params,
    String toolVersion,
    Integer exitCode,
    Boolean cancelRequested) {

    /** Applies the Python defaults for omitted values. */
    public DeploymentTaskDetail {
        action = action == null ? "up" : action;
        progress = progress == null ? new LinkedHashMap<>() : progress;
        params = params == null ? new LinkedHashMap<>() : params;
        cancelRequested = cancelRequested == null ? Boolean.FALSE : cancelRequested;
    }

    /**
     * Returns the summary part of this detail.
     *
     * @return summary view
     */
    public DeploymentTaskSummary toSummary() {
        return new DeploymentTaskSummary(deploymentId, action, namespace, clusterName, deployMode, status, phase,
            instanceJid, errorSummary, createdBy, createdAt, startedAt, finishedAt);
    }
}
