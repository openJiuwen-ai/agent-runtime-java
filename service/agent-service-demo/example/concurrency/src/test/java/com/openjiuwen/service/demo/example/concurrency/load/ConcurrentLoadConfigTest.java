/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.concurrency.load;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Tests for load runner configuration.
 *
 * @since 0.1.6
 */
class ConcurrentLoadConfigTest {
    @ParameterizedTest
    @CsvSource({"NaN, 0.95", "Infinity, 0.95", "-Infinity, 0.95", "1e999, 0.95", "invalid, 0.95",
        "0, 0", "0.8, 0.8", "1, 1"})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void fromEnvironment_minSuccessRate_usesDefaultForInvalidNumbers(String raw, double expected) {
        String key = ConcurrentLoadConfig.PROP_PREFIX + "min-success-rate";
        String previous = System.setProperty(key, raw);
        try {
            assertThat(ConcurrentLoadConfig.fromEnvironment().minSuccessRate()).isEqualTo(expected);
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }
}
