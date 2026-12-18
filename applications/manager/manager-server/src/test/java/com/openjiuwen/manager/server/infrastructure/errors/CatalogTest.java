/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link Catalog} and {@link AppError} (manager_server/infrastructure/errors/catalog.py and
 * app_error.py): language fallback, {@code str.format_map} with missing keys and the detail payload.
 *
 * @since 2026-12-18
 */
class CatalogTest {
    @Test
    void formatErrorMessage_languages_renderAndFallBack() {
        // Given
        Map<String, Object> params = Map.of("resource_id", "r1");

        // When / Then
        assertThat(Catalog.formatErrorMessage(ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, "zh-CN", params))
            .isEqualTo("Agent 资源不存在：r1");
        assertThat(Catalog.formatErrorMessage(ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, "EN", params))
            .isEqualTo("Agent resource not found: r1");
        assertThat(Catalog.formatErrorMessage(ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, "fr", params))
            .isEqualTo("Agent resource not found: r1");
        assertThat(Catalog.formatErrorMessage(ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, null, params))
            .isEqualTo("Agent resource not found: r1");
        assertThat(Catalog.formatErrorMessage("no_such_code", "zh")).isEqualTo("no_such_code");
    }

    @Test
    void formatErrorMessage_missingOrSpecialParams_keepPlaceholderAndPythonStr() {
        // Given
        Map<String, Object> none = new HashMap<>();
        none.put("resource_id", null);

        // When / Then
        assertThat(Catalog.formatErrorMessage(ErrorCodes.RESOURCE_ID_INVALID, "en"))
            .isEqualTo("Invalid resource ID: {resource_id} "
                + "(letters, digits, underscore and hyphen only; max 100 characters)");
        assertThat(Catalog.formatErrorMessage(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, "en", none))
            .isEqualTo("Resource ID already exists: None");
        assertThat(Catalog.formatErrorMessage(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, "en", Map.of("resource_id", true)))
            .isEqualTo("Resource ID already exists: True");
        assertThat(Catalog.formatErrorMessage(ErrorCodes.SKILL_PREBUILT_TEMPLATE_NOT_FOUND, "zh"))
            .isEqualTo("预置技能模板不存在或已被删除，请刷新列表后重试");
    }

    @Test
    void appError_constructor_defaultsAndDetail() {
        // Given
        AppError error = new AppError(" " + ErrorCodes.RESOURCE_ID_INVALID + " ",
            Map.of("resource_id", "a/b", "code", "ignored"));

        // When
        Map<String, Object> detail = error.toDetail("en");

        // Then
        assertThat(error.code()).isEqualTo(ErrorCodes.RESOURCE_ID_INVALID);
        assertThat(error.statusCode()).isEqualTo(400);
        assertThat(error.getMessage()).startsWith("Invalid resource ID: a/b ");
        assertThat(detail.get("code")).isEqualTo(ErrorCodes.RESOURCE_ID_INVALID);
        assertThat(detail.get("message")).isEqualTo(error.message("en"));
        assertThat(detail.get("resource_id")).isEqualTo("a/b");
        assertThat(detail).hasSize(3);
        assertThat(new AppError("x", 404).toDetail("zh")).containsExactly(Map.entry("code", "x"),
            Map.entry("message", "x"));
    }
}
