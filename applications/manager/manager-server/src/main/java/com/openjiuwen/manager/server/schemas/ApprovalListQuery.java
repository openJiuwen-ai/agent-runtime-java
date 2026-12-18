/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.BindParam;

/**
 * Port of manager_server/schemas/approval_schemas.py (ApprovalListQuery).
 *
 * <p>Query parameters of the admin-side approval list. Python {@code Literal} values are checked with
 * {@link Pattern} so the wire values stay plain strings.
 *
 * @param businessType business type, at most 64 chars
 * @param view todo or mine
 * @param status pending, approved, rejected, cancelled or expired
 * @param groupId group id, at most 64 chars
 * @param search matches request number, title and request reason (at most 128 chars)
 * @since 2026-12-18
 */
public record ApprovalListQuery(
    @BindParam("business_type") @Size(max = 64) String businessType,
    @Pattern(regexp = "todo|mine") String view,
    @Pattern(regexp = "pending|approved|rejected|cancelled|expired") String status,
    @BindParam("group_id") @Size(max = 64) String groupId,
    @Size(max = 128) String search) {
}
