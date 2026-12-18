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
 * Port of manager_server/schemas/skill_upload_schemas.py (SkillUploadInstallResultBody).
 *
 * @param clusterId cluster id, 1..64 chars
 * @param uploadId upload id, exactly 32 chars
 * @param digest package digest, 1..80 chars
 * @param status installed or failed
 * @param detail optional detail, at most 1024 chars
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SkillUploadInstallResultBody(
    @NotNull @Size(min = 1, max = 64) String clusterId,
    @NotNull @Size(min = 32, max = 32) String uploadId,
    @NotNull @Size(min = 1, max = 80) String digest,
    @NotNull @Pattern(regexp = "installed|failed") String status,
    @Size(max = 1024) String detail) {
}
