/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/approval_schemas.py (ApprovalActionBody).
 *
 * @param action approve or reject
 * @param comment optional comment, at most 1024 chars
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ApprovalActionBody(
    @NotNull @Pattern(regexp = "approve|reject") String action,
    @Size(max = 1024) String comment) {
}
