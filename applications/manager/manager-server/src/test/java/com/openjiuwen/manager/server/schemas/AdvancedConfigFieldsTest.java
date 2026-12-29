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
 * Port of tests/unit_tests/manager/test_advanced_config_fields.py (four switches and data validation).
 *
 * @since 2026-12-18
 */
class AdvancedConfigFieldsTest {
    @Test
    void createBody_onlyTemplateName_defaultsMatchCodeDefaults() {
        // Given / When
        AdvancedConfigTemplateCreateBody body = AdvancedConfigTemplateCreateBody.modelValidate(
            Map.of("template_name", "default advanced config"));

        // Then
        Map<String, Object> dumped = body.modelDump(false, false);
        for (Map.Entry<String, Boolean> entry : AdvancedConfigFields.DEFAULT_ADVANCED_CONFIG_SWITCHES.entrySet()) {
            assertThat(dumped.get(entry.getKey())).as(entry.getKey()).isEqualTo(entry.getValue());
        }
        assertThat(body.enabled()).isTrue();
        assertThat(body.data()).isNull();
    }

    @Test
    void validateAdvancedConfigData_nullOrObject_accepted() {
        assertThat(AdvancedConfigFields.validateAdvancedConfigData(null)).isEqualTo(Optional.empty());
        assertThat(AdvancedConfigFields.validateAdvancedConfigData(Map.of("k", 1))).contains(Map.of("k", 1));
    }

    @Test
    void validateAdvancedConfigData_nonObject_rejected() {
        assertThatThrownBy(() -> AdvancedConfigFields.validateAdvancedConfigData(List.of(1, 2)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("advanced_config_template.data must be a JSON object or null");
    }

    @Test
    void normalizeAdvancedConfigSwitches_requireAll_missingRejectedCompleteAccepted() {
        assertThatThrownBy(() -> AdvancedConfigFields.normalizeAdvancedConfigSwitches(
            Map.of("a4p_enabled", true), true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("missing required field");
        Map<String, Boolean> out = AdvancedConfigFields.normalizeAdvancedConfigSwitches(
            new LinkedHashMap<>(AdvancedConfigFields.DEFAULT_ADVANCED_CONFIG_SWITCHES), true);
        assertThat(out).isEqualTo(AdvancedConfigFields.DEFAULT_ADVANCED_CONFIG_SWITCHES);
    }

    @Test
    void normalizeAdvancedConfigSwitches_patch_onlyPresentKeys() {
        assertThat(AdvancedConfigFields.normalizeAdvancedConfigSwitches(Map.of("a4p_enabled", true)))
            .isEqualTo(Map.of("a4p_enabled", true));
    }

    @Test
    void normalizeAdvancedConfigSwitches_nonBool_rejected() {
        assertThatThrownBy(() -> AdvancedConfigFields.normalizeAdvancedConfigSwitches(Map.of("a4p_enabled", 1)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("advanced_config_template.a4p_enabled must be a boolean");
    }
}
