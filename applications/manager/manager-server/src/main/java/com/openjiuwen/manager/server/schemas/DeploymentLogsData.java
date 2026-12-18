/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.List;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentLogsData}).
 *
 * <p>Page of deployment log lines.
 *
 * @param items log lines
 * @param lastSeq last sequence number returned
 * @param truncated whether older lines were truncated (default false)
 * @since 2026-12-18
 */
public record DeploymentLogsData(List<DeploymentLogItem> items, long lastSeq, Boolean truncated) {

    /** Applies the Python defaults for omitted values. */
    public DeploymentLogsData {
        truncated = truncated == null ? Boolean.FALSE : truncated;
    }
}
