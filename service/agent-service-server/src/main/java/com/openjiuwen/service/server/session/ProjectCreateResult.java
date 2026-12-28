/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

/**
 * Result of an atomic project create-or-restore operation.
 *
 * @param project the created or restored project
 * @param isRestored whether an existing hidden project was restored rather than a new one created
 * @since 2026-12-21
 */
public record ProjectCreateResult(ProjectMetadata project, boolean isRestored) {
}
