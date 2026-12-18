/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import jakarta.validation.constraints.Size;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code OrgUpdateBody}.
 *
 * @param displayName new display name (at most 128 characters), or null to keep
 * @param status new status (at most 16 characters), or null to keep
 * @since 2026-12-18
 */
public record OrgUpdateBody(@Size(max = 128) String displayName, @Size(max = 16) String status) {
}
