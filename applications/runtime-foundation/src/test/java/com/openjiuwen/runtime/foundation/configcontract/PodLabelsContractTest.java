/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of foundation/tests/unit_tests/test_pod_labels_contract.py (pod_labels template field contract shared by
 * Manager / Runtime).
 *
 * @since 2026-12-18
 */
class PodLabelsContractTest {
    private static Map<String, Object> kwargs(Object labels) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pod_labels", labels);
        return out;
    }

    private static Map<String, Object> labels(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void normalizePodLabelsFields_fieldAbsent_leavesKwargsUntouched() {
        // Given
        Map<String, Object> kw = new LinkedHashMap<>(Map.of("template_id", "t1"));

        // When
        TemplateSpec.normalizePodLabelsFields("t1", kw);

        // Then
        assertThat(kw).doesNotContainKey("pod_labels");
    }

    @Test
    void normalizePodLabelsFields_null_becomesEmptyMap() {
        // Given
        Map<String, Object> kw = kwargs(null);

        // When
        TemplateSpec.normalizePodLabelsFields("t1", kw);

        // Then
        assertThat(kw.get("pod_labels")).isEqualTo(Map.of());
    }

    @Test
    void normalizePodLabelsFields_validLabels_areKept() {
        // Given
        Map<String, Object> value = labels("team", "platform", "env", "",
                "billing.jiuwenswarm.io/cost-center", "cc-42");
        Map<String, Object> kw = kwargs(value);

        // When
        TemplateSpec.normalizePodLabelsFields("t1", kw);

        // Then
        assertThat(kw.get("pod_labels")).isEqualTo(value);
    }

    @Test
    void normalizePodLabelsFields_nonObject_isRejected() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePodLabelsFields("t1", kwargs(List.of("a=b"))))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("object");
    }

    @Test
    void normalizePodLabelsFields_nonStringValue_isRejected() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePodLabelsFields("t1", kwargs(labels("team", 1))))
                .isInstanceOf(ConfigContractError.class)
                .hasMessage("template 't1' pod_labels['team'] must be a string, got 1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"jiuwenswarm-component", "app"})
    void normalizePodLabelsFields_reservedKey_isRejected(String key) {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePodLabelsFields("t1", kwargs(labels(key, "x"))))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("reserved");
    }

    @ParameterizedTest
    @ValueSource(strings = {"kubernetes.io/hostname", "K8s.io/foo", "k8s.io/bar"})
    void normalizePodLabelsFields_forbiddenPrefix_isRejected(String key) {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePodLabelsFields("t1", kwargs(labels(key, "x"))))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("forbidden prefix");
    }

    @Test
    void normalizePodLabelsFields_invalidKey_isRejected() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePodLabelsFields("t1", kwargs(labels("-bad", "x"))))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("invalid pod_labels key");
    }

    @Test
    void normalizePodLabelsFields_invalidValue_isRejected() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePodLabelsFields("t1", kwargs(labels("team", "-bad"))))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("invalid pod_labels value");
    }
}
