/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_a2ui_fields.py (A2UI switches, protocol version and data validation).
 *
 * @since 2026-12-18
 */
class A2uiFieldsTest {
    @Test
    void createBody_onlyTemplateName_defaultsMatchCodeDefaults() {
        // Given / When
        A2uiTemplateCreateBody body = A2uiTemplateCreateBody.modelValidate(Map.of("template_name", "default A2UI"));

        // Then
        Map<String, Object> dumped = body.modelDump(false, false);
        for (Map.Entry<String, Boolean> entry : A2uiFields.DEFAULT_A2UI_SWITCHES.entrySet()) {
            assertThat(dumped.get(entry.getKey())).as(entry.getKey()).isEqualTo(entry.getValue());
        }
        assertThat(body.enabled()).isTrue();
        assertThat(body.protocolVersion()).isEqualTo(A2uiFields.DEFAULT_A2UI_PROTOCOL_VERSION);
        assertThat(body.data()).isNull();
    }

    @Test
    void validateA2uiData_nullOrObject_accepted() {
        assertThat(A2uiFields.validateA2uiData(null)).isEqualTo(Optional.empty());
        assertThat(A2uiFields.validateA2uiData(Map.of("k", 1))).contains(Map.of("k", 1));
    }

    @Test
    void validateA2uiData_nonObject_rejected() {
        assertThatThrownBy(() -> A2uiFields.validateA2uiData(List.of(1, 2)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("JSON object or null");
    }

    @Test
    void normalizeA2uiSwitches_requireAll_missingRejectedCompleteAccepted() {
        assertThatThrownBy(() -> A2uiFields.normalizeA2uiSwitches(Map.of("a2ui_enabled", true), true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a2ui_template missing required field 'stream_validation_enabled'");
        Map<String, Boolean> out = A2uiFields.normalizeA2uiSwitches(
            new LinkedHashMap<>(A2uiFields.DEFAULT_A2UI_SWITCHES), true);
        assertThat(out).isEqualTo(A2uiFields.DEFAULT_A2UI_SWITCHES);
    }

    @Test
    void normalizeA2uiSwitches_patch_onlyPresentKeys() {
        assertThat(A2uiFields.normalizeA2uiSwitches(Map.of("a2ui_enabled", true)))
            .isEqualTo(Map.of("a2ui_enabled", true));
    }

    @Test
    void normalizeA2uiSwitches_nonBool_rejected() {
        assertThatThrownBy(() -> A2uiFields.normalizeA2uiSwitches(Map.of("a2ui_enabled", 1)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a2ui_template.a2ui_enabled must be a boolean");
    }

    @Test
    void normalizeA2uiProtocolVersion_only08Allowed() {
        assertThat(A2uiFields.normalizeA2uiProtocolVersion(null)).isEqualTo("0.8");
        assertThat(A2uiFields.normalizeA2uiProtocolVersion(" 0.8 ")).isEqualTo("0.8");
        assertThatThrownBy(() -> A2uiFields.normalizeA2uiProtocolVersion("0.9"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a2ui_template.protocol_version must be one of ['0.8'], got '0.9'");
    }
}
