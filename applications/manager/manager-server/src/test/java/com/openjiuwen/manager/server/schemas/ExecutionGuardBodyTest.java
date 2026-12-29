/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_execution_guard_body.py (Manager-side execution guard body validation,
 * same rules as the Gateway copy).
 *
 * @since 2026-12-18
 */
class ExecutionGuardBodyTest {
    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> body, String key) {
        return (Map<String, Object>) body.get(key);
    }

    @Test
    void validateExecutionGuardBody_defaultBody_accepted() {
        assertThat(ExecutionGuardBody.validateExecutionGuardBody(ExecutionGuardBody.DEFAULT_EXECUTION_GUARD_BODY))
            .isEqualTo(ExecutionGuardBody.DEFAULT_EXECUTION_GUARD_BODY);
    }

    @Test
    void validateExecutionGuardBody_missingField_rejected() {
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        section(body, "model_anomaly_detection_rail").remove("transient_max_retries");
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("model_anomaly_detection_rail is missing fields: transient_max_retries");
    }

    @Test
    void validateExecutionGuardBody_repeatWindowTooSmall_rejected() {
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        section(body, "model_anomaly_detection_rail").put("repeat_window_chars", 10);
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("repeat_window_chars must be >= 384");
    }

    @Test
    void validateExecutionGuardBody_criticalBelowWarning_rejected() {
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        section(body, "circuit_breaker").put("critical_threshold", 5);
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("critical_threshold must be >= warning_threshold");
    }

    @Test
    void validateExecutionGuardBody_unknownField_rejected() {
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        section(body, "model_anomaly_detection_rail").put("backoff_seconds", List.of(0.5));
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("model_anomaly_detection_rail contains unknown fields: backoff_seconds");
    }

    @Test
    void validateExecutionGuardBody_intAboveInt32Max_rejected() {
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        section(body, "model_anomaly_detection_rail").put("max_retries", 2_147_483_648L);
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("max_retries must be <= 2147483647");
        section(body, "model_anomaly_detection_rail").put("max_retries", new BigInteger("99999999999999999999"));
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .hasMessage("max_retries must be <= 2147483647");
    }

    @Test
    void validateExecutionGuardBody_boolOrFloatForInt_rejected() {
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        section(body, "model_anomaly_detection_rail").put("max_retries", true);
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .hasMessage("max_retries must be an integer");
        section(body, "model_anomaly_detection_rail").put("max_retries", 2.0);
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .hasMessage("max_retries must be an integer");
    }

    @Test
    void validateExecutionGuardBody_nonObjectOrExtraTopLevel_rejected() {
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(List.of()))
            .hasMessage("body must be an object");
        Map<String, Object> body = ExecutionGuardBody.defaultExecutionGuardBody();
        body.put("extra", 1);
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(body))
            .hasMessage("body contains unknown fields: extra");
        Map<String, Object> notBool = ExecutionGuardBody.defaultExecutionGuardBody();
        section(notBool, "circuit_breaker").put("enabled", "yes");
        assertThatThrownBy(() -> ExecutionGuardBody.validateExecutionGuardBody(notBool))
            .hasMessage("circuit_breaker.enabled must be a boolean");
    }
}
