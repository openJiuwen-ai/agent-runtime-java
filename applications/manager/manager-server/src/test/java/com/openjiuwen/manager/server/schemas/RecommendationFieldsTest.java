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
 * Port of tests/unit_tests/manager/test_recommendation_fields.py (switches, model and data validation).
 *
 * @since 2026-12-18
 */
class RecommendationFieldsTest {
    @Test
    void createBody_onlyTemplateName_defaultsMatchCodeDefaults() {
        // Given / When
        RecommendationTemplateCreateBody body = RecommendationTemplateCreateBody.modelValidate(
            Map.of("template_name", "default recommendation"));

        // Then
        Map<String, Object> dumped = body.modelDump(false, false);
        for (Map.Entry<String, Boolean> entry : RecommendationFields.DEFAULT_RECOMMENDATION_SWITCHES.entrySet()) {
            assertThat(dumped.get(entry.getKey())).as(entry.getKey()).isEqualTo(entry.getValue());
        }
        assertThat(body.enabled()).isTrue();
        assertThat(body.model()).isEmpty();
        assertThat(body.data()).isNull();
    }

    @Test
    void validateRecommendationData_nullOrObject_accepted() {
        assertThat(RecommendationFields.validateRecommendationData(null)).isEqualTo(Optional.empty());
        assertThat(RecommendationFields.validateRecommendationData(Map.of("k", 1))).contains(Map.of("k", 1));
    }

    @Test
    void validateRecommendationData_nonObject_rejected() {
        assertThatThrownBy(() -> RecommendationFields.validateRecommendationData(List.of(1, 2)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("recommendation_template.data must be a JSON object or null");
    }

    @Test
    void normalizeRecommendationSwitches_requireAll_missingRejectedCompleteAccepted() {
        assertThatThrownBy(() -> RecommendationFields.normalizeRecommendationSwitches(
            Map.of("topic_enabled", true), true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("recommendation_template missing required field 'prompt_enabled'");
        Map<String, Boolean> out = RecommendationFields.normalizeRecommendationSwitches(
            new LinkedHashMap<>(RecommendationFields.DEFAULT_RECOMMENDATION_SWITCHES), true);
        assertThat(out).isEqualTo(RecommendationFields.DEFAULT_RECOMMENDATION_SWITCHES);
    }

    @Test
    void normalizeRecommendationSwitches_patch_onlyPresentKeys() {
        assertThat(RecommendationFields.normalizeRecommendationSwitches(Map.of("topic_enabled", true)))
            .isEqualTo(Map.of("topic_enabled", true));
    }

    @Test
    void normalizeRecommendationSwitches_nonBool_rejected() {
        assertThatThrownBy(() -> RecommendationFields.normalizeRecommendationSwitches(Map.of("prompt_enabled", 1)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("recommendation_template.prompt_enabled must be a boolean");
    }

    @Test
    void normalizeRecommendationModel_templateIdAcceptedCredentialRejected() {
        assertThat(RecommendationFields.normalizeRecommendationModel(null)).isEmpty();
        assertThat(RecommendationFields.normalizeRecommendationModel("  model-abc  ")).isEqualTo("model-abc");
        assertThatThrownBy(() -> RecommendationFields.normalizeRecommendationModel("sk-api_key-xxx"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not credentials");
    }

    @Test
    void normalizeRecommendationModel_over128Chars_rejected() {
        assertThat(RecommendationFields.normalizeRecommendationModel("m".repeat(128))).hasSize(128);
        assertThatThrownBy(() -> RecommendationFields.normalizeRecommendationModel("m".repeat(129)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("recommendation_template.model must be at most 128 characters");
    }
}
