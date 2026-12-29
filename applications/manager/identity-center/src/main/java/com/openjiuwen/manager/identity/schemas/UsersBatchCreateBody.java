/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code UsersBatchCreateBody}.
 *
 * <p>Batch user creation request body (the frontend parses Excel/CSV and submits JSON).
 *
 * @param users rows to create, 1..500 entries (required)
 * @since 2026-12-18
 */
public record UsersBatchCreateBody(@NotNull @Size(min = 1, max = 500) List<@Valid UserBatchItem> users) {
}
