/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.concurrency.load;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.time.Duration;

/**
 * Tests for the configuration summary printed by the load runner.
 *
 * @since 0.1.6
 */
class ConcurrentLoadConfigSummaryTest {
    @Test
    void toString_distinctSettings_formatsBothPartsOfSummary() {
        ConcurrentLoadConfig config = new ConcurrentLoadConfig("both", "http://localhost:8096",
            "http://localhost:18090", 20, 4, true, 2, Duration.ofSeconds(15), 0.85D, 50, 3);

        String summary = config.toString();

        assertThat(summary).startsWith("ConcurrentLoadConfig{mode=both, baseUrl=http://localhost:8096, "
            + "a2aBaseUrl=http://localhost:18090, sessions=20, concurrency=4, stream=true, warmup=2, timeout=PT15S, ")
            .endsWith("minSuccessRate=%.2f, lookupDelayMs=50, roundsPerSession=3}".formatted(0.85D));
    }
}
