/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateUpdateBody;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Tests of manager_server/core/template/extension_config_template.py (no dedicated Python unit test exists; the
 * cases follow the Python source): hook config normalization, the schedule requirement that depends on the
 * merged hook_type, and the default custom_config.
 *
 * @since 2026-12-18
 */
class ExtensionConfigTemplateServiceTest {
    private static final String TABLE = "extension_config_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> scheduleRow() {
        return map("id", 1L, "template_id", "ext-1", "template_name", "cron", "description", null,
                "component", "gateway", "hook_type", "schedule",
                "hook_config", map("handler", "pkg.mod:run", "schedule", "0 */5 * * *"),
                "custom_config", map(), "enabled", true, "data", null, "created_at", null, "updated_at", null);
    }

    @Test
    void validateHookConfig_blankSchedule_droppedForNonScheduleHook() {
        // Given / When
        Map<String, Object> cfg = ExtensionConfigTemplate.validateHookConfig(
                map("handler", " pkg.mod:run ", "schedule", "  ", "params", null), "pre_request");

        // Then: exclude_none dump, schedule removed, handler stripped
        assertThat(cfg).isEqualTo(map("handler", "pkg.mod:run"));
    }

    @Test
    void validateHookConfig_scheduleHookWithoutSchedule_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> ExtensionConfigTemplate.validateHookConfig(map("handler", "h"), "schedule"))
                .hasMessage("hook_config.schedule is required when hook_type=schedule");
    }

    @Test
    void create_missingCustomConfig_storesEmptyObject() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        ExtensionConfigTemplateService service = new ExtensionConfigTemplateService(handler, push);

        // When
        ExtensionConfigTemplateOut out = service.create(ExtensionConfigTemplateCreateBody.modelValidate(map(
                "template_name", "hook", "component", "gateway", "hook_type", "pre_request",
                "hook_config", map("handler", "pkg.mod:run"))));

        // Then
        Map<String, Object> payload = handler.created.get(0).payload();
        assertThat(payload).containsEntry("custom_config", map())
                .containsEntry("hook_config", map("handler", "pkg.mod:run"));
        assertThat(out.hookType()).isEqualTo("pre_request");
    }

    @Test
    void update_hookConfigWithoutSchedule_rejectedForExistingScheduleHook() {
        // Given: the merged hook_type comes from the existing row
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, scheduleRow());
        ExtensionConfigTemplateService service = new ExtensionConfigTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("ext-1", ExtensionConfigTemplateUpdateBody.modelValidate(
                map("hook_config", map("handler", "pkg.mod:other")))))
                .hasMessage("hook_config.schedule is required when hook_type=schedule");
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        assertThat(handler.updated).isEmpty();
    }

    @Test
    void update_hookTypeChangedWithHookConfig_usesNewHookType() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, scheduleRow());
        ExtensionConfigTemplateService service = new ExtensionConfigTemplateService(handler, push);

        // When
        ExtensionConfigTemplateOut out = service.update("ext-1", ExtensionConfigTemplateUpdateBody.modelValidate(
                map("hook_type", "error", "hook_config", map("handler", "pkg.mod:other")))).orElseThrow();

        // Then
        verify(push).updateTemplateOnReferencingGateways(eq(handler), eq("extension_config_templates"), eq("ext-1"),
                eq(map("hook_type", "error", "hook_config", map("handler", "pkg.mod:other"))));
        assertThat(out.hookType()).isEqualTo("error");
    }
}
