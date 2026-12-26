/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for async delegation timeout configuration on {@link A2AProperties}.
 *
 * @since 0.1.0
 */
class A2APropertiesDelegationTest {
    @Test
    void delegationTimeoutsDefaultToDisabled() {
        A2AProperties properties = new A2AProperties();

        assertThat(properties.getDelegation().getExecutionNoticeTimeoutSeconds()).isEqualTo(-1L);
        assertThat(properties.getDelegation().getResultTimeoutSeconds()).isEqualTo(-1L);
        assertThat(properties.executionNoticeTimeoutMillis()).isEqualTo(-1L);
        assertThat(properties.resultTimeoutMillis()).isEqualTo(-1L);
        assertThatCode(properties::validateDelegation).doesNotThrowAnyException();
    }

    @Test
    void delegationTimeoutsConvertSecondsToMillis() {
        A2AProperties properties = new A2AProperties();
        properties.getDelegation().setExecutionNoticeTimeoutSeconds(5);
        properties.getDelegation().setResultTimeoutSeconds(10);

        properties.validateDelegation();

        assertThat(properties.executionNoticeTimeoutMillis()).isEqualTo(5_000L);
        assertThat(properties.resultTimeoutMillis()).isEqualTo(10_000L);
    }

    @Test
    void zeroOrNegativeTimeoutOtherThanDisabledFailsValidation() {
        A2AProperties properties = new A2AProperties();
        properties.getDelegation().setExecutionNoticeTimeoutSeconds(0);
        assertThatThrownBy(properties::validateDelegation)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("execution-notice-timeout-seconds")
                .hasMessageContaining("0");
        assertThatThrownBy(properties::executionNoticeTimeoutMillis)
                .isInstanceOf(IllegalStateException.class);

        properties.getDelegation().setExecutionNoticeTimeoutSeconds(-1);
        properties.getDelegation().setResultTimeoutSeconds(-2);
        assertThatThrownBy(properties::validateDelegation)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("result-timeout-seconds")
                .hasMessageContaining("-2");

        properties.getDelegation().setResultTimeoutSeconds(0);
        assertThatThrownBy(properties::resultTimeoutMillis)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void overflowingTimeoutFailsValidation() {
        A2AProperties properties = new A2AProperties();
        properties.getDelegation().setExecutionNoticeTimeoutSeconds(Long.MAX_VALUE);
        assertThatThrownBy(properties::validateDelegation)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("execution-notice-timeout-seconds overflows milliseconds");

        properties.getDelegation().setExecutionNoticeTimeoutSeconds(-1);
        properties.getDelegation().setResultTimeoutSeconds(Long.MAX_VALUE / 1000L + 1L);
        assertThatThrownBy(properties::validateDelegation)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("result-timeout-seconds overflows milliseconds");
    }

    @Test
    void nullDelegationDefaultsToDisabled() {
        A2AProperties properties = new A2AProperties();
        properties.setDelegation(null);

        assertThat(properties.executionNoticeTimeoutMillis()).isEqualTo(-1L);
        assertThat(properties.resultTimeoutMillis()).isEqualTo(-1L);
        assertThatCode(properties::validateDelegation).doesNotThrowAnyException();
    }
}
