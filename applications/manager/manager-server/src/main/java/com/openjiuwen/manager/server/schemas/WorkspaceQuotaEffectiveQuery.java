/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.BindParam;

/**
 * Port of manager_server/schemas/quota_schemas.py (class {@code WorkspaceQuotaEffectiveQuery}).
 *
 * <p>Query for the effective quota of a user under a given group/bot (bound from query parameters).
 *
 * @param userId user id ({@code user_id}, required, non-empty)
 * @param groupId group id ({@code group_id}, required, non-empty)
 * @param botId bot id ({@code bot_id}, required, non-empty)
 * @since 2026-12-18
 */
public record WorkspaceQuotaEffectiveQuery(
    @BindParam("user_id") @NotNull @Size(min = 1) String userId,
    @BindParam("group_id") @NotNull @Size(min = 1) String groupId,
    @BindParam("bot_id") @NotNull @Size(min = 1) String botId) {
}
