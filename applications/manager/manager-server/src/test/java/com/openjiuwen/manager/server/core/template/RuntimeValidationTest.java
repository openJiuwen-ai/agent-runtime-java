/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of the pure-function cases of tests/unit_tests/manager/test_runtime_validation_friendly.py (classification
 * of foundation validation sentences into localizable errors). The preflight and router cases of that file belong
 * to the instanceresource and routers packages.
 *
 * @since 2026-12-18
 */
class RuntimeValidationTest {
    private static final String DUP_ENV = "containers[0].env[1].name 'QA_V_RUN' duplicates an earlier env entry";

    @Test
    void classifyMessage_duplicateEnv_returnsDuplicateEnvName() {
        // Given / When
        Optional<TemplateValidationError> err = RuntimeValidation.classifyMessage(DUP_ENV);

        // Then
        assertThat(err).isPresent();
        assertThat(err.get().getCode()).isEqualTo("duplicate_env_name");
        assertThat(err.get().getFields()).containsEntry("name", "QA_V_RUN");
        assertThat(err.get().getMessage()).contains("QA_V_RUN").contains("重复");
    }

    @Test
    void classifyMessage_volumesNotMounted_parsesNameList() {
        // Given / When
        Optional<TemplateValidationError> err = RuntimeValidation.classifyMessage(
                "template 'tpl-1' volumes not mounted by any container: ['data1', 'data2']");

        // Then
        assertThat(err.get().getCode()).isEqualTo("volumes_not_mounted");
        assertThat(err.get().getFields()).containsEntry("names", List.of("data1", "data2"))
                .containsEntry("name", "data1, data2");
    }

    @Test
    void classifyMessage_volumeNamesOnNextLine_notClassified() {
        // Given: like Python re without DOTALL, the name list must sit on the same line
        String text = "template 'tpl-1' volumes not mounted by any container:\n['data1']\ntrailer";

        // When / Then
        assertThat(RuntimeValidation.classifyMessage(text)).isEmpty();
    }

    @Test
    void classifyMessage_undefinedVolumeMount_returnsVolumeMountUndefined() {
        // Given / When
        Optional<TemplateValidationError> err = RuntimeValidation.classifyMessage(
                "containers[0].volumeMounts[0].name 'data' is not defined in the template volumes");

        // Then
        assertThat(err.get().getCode()).isEqualTo("volume_mount_undefined");
        assertThat(err.get().getFields()).containsEntry("name", "data");
    }

    @Test
    void classifyMessage_unknownOrBlank_returnsEmpty() {
        // Given / When / Then
        assertThat(RuntimeValidation.classifyMessage("something else")).isEmpty();
        assertThat(RuntimeValidation.classifyMessage("  ")).isEmpty();
        assertThat(RuntimeValidation.classifyMessage(null)).isEmpty();
    }

    @Test
    void raiseFromValidationErrors_rootCauseWithCascade_dropsCascadeNoise() {
        // Given
        List<Map<String, String>> errors = List.of(
                Map.of("path", "containers[0]", "message", DUP_ENV),
                Map.of("path", "containers[c-1]",
                        "message", "referenced container not present in the containers section"),
                Map.of("path", "templates[tpl-1]",
                        "message", "template 'tpl-1' main_container_id 'c-1' not present in the containers section"));

        // When
        TemplateValidationError err = catchThrowableOfType(TemplateValidationError.class,
                () -> RuntimeValidation.raiseFromValidationErrors(errors, "tpl-1"));

        // Then
        assertThat(err.getCode()).isEqualTo("duplicate_env_name");
        assertThat(err.getMessage()).doesNotContain("not present");
    }

    @Test
    void raiseFromValidationErrors_onlyCascade_keepsOriginalTextWithSinglePrefix() {
        // Given
        List<Map<String, String>> errors = List.of(
                Map.of("path", "templates[tpl-1]",
                        "message", "template 'tpl-1' main_container_id 'c-1' not present in the containers section"),
                Map.of("path", "containers[0].container_id", "message", "not referenced by any template: 'orphan'"));

        // When
        IllegalArgumentException err = catchThrowableOfType(IllegalArgumentException.class,
                () -> RuntimeValidation.raiseFromValidationErrors(errors, "tpl-1"));

        // Then
        String text = err.getMessage();
        assertThat(err).isNotInstanceOf(TemplateValidationError.class);
        assertThat(text).startsWith("runtime config validation failed template_id=tpl-1: ");
        assertThat(text.split("runtime config validation failed", -1)).hasSize(2);
        assertThat(text).contains("not present in the containers section").contains("not referenced by any template");
    }

    @Test
    void raiseFromValidationErrors_noErrors_doesNothing() {
        // Given / When / Then
        RuntimeValidation.raiseFromValidationErrors(List.of(), "tpl-1");
    }

    @Test
    void raiseFromValidationErrors_unclassifiedWithoutTemplateId_usesPlainPrefix() {
        // Given / When / Then
        assertThatThrownBy(() -> RuntimeValidation.raiseFromValidationErrors(
                List.of(Map.of("path", "", "message", "bad thing"))))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("runtime config validation failed: bad thing");
    }

    @Test
    void maybeClassifyValueError_runtimeEnglishSentence_upgraded() {
        // Given / When
        IllegalArgumentException upgraded = RuntimeValidation.maybeClassifyValueError(
                new IllegalArgumentException(DUP_ENV));
        IllegalArgumentException plain = new IllegalArgumentException("other");

        // Then
        assertThat(upgraded).isInstanceOf(TemplateValidationError.class);
        assertThat(((TemplateValidationError) upgraded).getCode()).isEqualTo("duplicate_env_name");
        assertThat(RuntimeValidation.maybeClassifyValueError(plain)).isSameAs(plain);
    }

    @Test
    void validationHttpDetail_fieldsMerged_exposesCodeForFrontend() {
        // Given
        TemplateValidationError err = new TemplateValidationError("duplicate_env_name", "x",
                Map.of("name", "QA_V_RUN"));

        // When
        Map<String, Object> detail = RuntimeValidation.validationHttpDetail(err);

        // Then
        assertThat(detail).containsExactly(
                Map.entry("code", "duplicate_env_name"), Map.entry("message", "x"), Map.entry("name", "QA_V_RUN"));
    }

    @Test
    void templateInUseError_noMessage_defaultsToCodeAndCount() {
        // Given / When
        TemplateInUseError err = new TemplateInUseError("agent_templates_referenced", 2);

        // Then
        assertThat(err.getMessage()).isEqualTo("agent_templates_referenced: 2");
        assertThat(err.getCount()).isEqualTo(2);
        assertThat(err).isInstanceOf(IllegalArgumentException.class);
    }
}
