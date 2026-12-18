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

/**
 * Port of foundation/tests/unit_tests/test_periodic_refresh_contract.py (periodic refresh template field contract
 * shared by Manager / Runtime).
 *
 * @since 2026-12-18
 */
class PeriodicRefreshContractTest {
    private static Map<String, Object> kwargs(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void normalizePeriodicRefreshFields_disabled_allowsEmptyTimes() {
        // Given
        Map<String, Object> kw = kwargs("periodic_refresh_enabled", false, "periodic_refresh_times", List.of(),
                "periodic_refresh_timezone", "Europe/Berlin");

        // When
        TemplateSpec.normalizePeriodicRefreshFields("t1", kw);

        // Then
        assertThat(kw.get("periodic_refresh_enabled")).isEqualTo(false);
        assertThat(kw.get("periodic_refresh_times")).isEqualTo(List.of());
        assertThat(kw.get("periodic_refresh_timezone")).isEqualTo("Europe/Berlin");
    }

    @Test
    void normalizePeriodicRefreshFields_enabled_normalizesAndDedupesTimes() {
        // Given
        Map<String, Object> kw = kwargs("periodic_refresh_enabled", true,
                "periodic_refresh_times", List.of("13:00", "1:00", "01:00"), "periodic_refresh_timezone", "UTC");

        // When
        TemplateSpec.normalizePeriodicRefreshFields("t1", kw);

        // Then
        assertThat(kw.get("periodic_refresh_times")).isEqualTo(List.of("01:00", "13:00"));
        assertThat(kw.get("periodic_refresh_timezone")).isEqualTo("UTC");
    }

    @Test
    void normalizePeriodicRefreshFields_enabledWithoutTimes_isRejected() {
        // Given
        Map<String, Object> kw = kwargs("periodic_refresh_enabled", true, "periodic_refresh_times", List.of(),
                "periodic_refresh_timezone", "Asia/Shanghai");

        // When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePeriodicRefreshFields("t1", kw))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("at least one");
    }

    @Test
    void normalizePeriodicRefreshFields_localTimezone_isRejected() {
        // Given
        Map<String, Object> kw = kwargs("periodic_refresh_enabled", false, "periodic_refresh_timezone", "local");

        // When / Then
        assertThatThrownBy(() -> TemplateSpec.normalizePeriodicRefreshFields("t1", kw))
                .isInstanceOf(ConfigContractError.class).hasMessageContaining("local");
    }

    @Test
    void normalizePeriodicRefreshFields_fieldsAbsent_leavesKwargsUntouched() {
        // Given
        Map<String, Object> kw = kwargs("template_id", "t1");

        // When
        TemplateSpec.normalizePeriodicRefreshFields("t1", kw);

        // Then
        assertThat(kw).doesNotContainKey("periodic_refresh_enabled");
    }
}
