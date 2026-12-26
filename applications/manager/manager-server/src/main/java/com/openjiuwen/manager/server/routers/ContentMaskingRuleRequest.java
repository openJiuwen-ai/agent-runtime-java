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
 * <p>Outbound web content masking rule (Python class {@code ContentMaskingRuleRequest}); same
 * shape as the Gateway {@code content_masking_config.rules} entries. Surrounding whitespace of
 * both strings is stripped before validation ({@code str_strip_whitespace=True}).
 *
 * @param title rule title, 1 to 64 characters after stripping
 * @param pattern regular expression, 1 to 256 characters after stripping
 * @since 2026-12-18
 */
public record ContentMaskingRuleRequest(
        @NotNull @Size(min = 1, max = 64) String title,
        @NotNull @Size(min = 1, max = 256) String pattern) {

    /**
     * Strips surrounding whitespace like Pydantic {@code str_strip_whitespace}.
     */
    public ContentMaskingRuleRequest {
        title = title == null ? null : title.strip();
        pattern = pattern == null ? null : pattern.strip();
    }
}
