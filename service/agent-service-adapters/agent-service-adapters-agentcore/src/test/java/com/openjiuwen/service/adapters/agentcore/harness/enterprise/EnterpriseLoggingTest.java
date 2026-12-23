/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Verifies the harness level the gateway logging configuration answers.
 */
class EnterpriseLoggingTest {

    @Test
    void theHarnessColumnNamesTheLevelAndTheNamesMapToTheJavaOnes() {
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of("harness", "debug")))).isEqualTo("DEBUG");
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of("harness", "WARNING")))).isEqualTo("WARN");
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of("harness", "CRITICAL")))).isEqualTo("ERROR");
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of("harness", "INFO")))).isEqualTo("INFO");
    }

    @Test
    void anythingUnknownOrMissingKeepsInfo() {
        assertThat(EnterpriseLogging.harnessLevel(null)).isEqualTo("INFO");
        assertThat(EnterpriseLogging.harnessLevel(List.of())).isEqualTo("INFO");
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of()))).isEqualTo("INFO");
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of("harness", "TRACE")))).isEqualTo("INFO");
        assertThat(EnterpriseLogging.harnessLevel(List.of(Map.of("level", "DEBUG")))).isEqualTo("INFO");
    }
}
