/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import jakarta.validation.constraints.NotNull;

/**
 * Port of identity_center/schemas/auth_schemas.py {@code RefreshBody}.
 *
 * @param refreshToken refresh token to rotate (required)
 * @since 2026-12-18
 */
public record RefreshBody(@NotNull String refreshToken) {
}
