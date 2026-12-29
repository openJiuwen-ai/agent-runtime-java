/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

/**
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentLogItem}).
 *
 * <p>One deployment log line.
 *
 * @param seq sequence number
 * @param content log text
 * @param createdAt creation time (ISO string)
 * @since 2026-12-18
 */
public record DeploymentLogItem(long seq, String content, String createdAt) {
}
