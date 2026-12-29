/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/model-response-language-default}
 * (Python class {@code ModelResponseLanguageDefaultUpsertRequest}).
 *
 * @param modelResponseLanguage default model response language, 2 to 8 characters
 * @since 2026-12-18
 */
public record ModelResponseLanguageDefaultUpsertRequest(
        @NotNull @Size(min = 2, max = 8) String modelResponseLanguage) {
}
