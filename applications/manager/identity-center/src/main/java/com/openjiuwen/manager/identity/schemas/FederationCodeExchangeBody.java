/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of identity_center/schemas/federation_schemas.py {@code FederationCodeExchangeBody}.
 *
 * @param code one-time federation login code (1..256 characters)
 * @since 2026-12-18
 */
public record FederationCodeExchangeBody(@NotNull @Size(min = 1, max = 256) String code) {
}
