/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CallbackInvokerTest {
    @Test
    void handlesOnlyCallbackFailuresOnTheCallingThread() {
        Thread caller = Thread.currentThread();
        IllegalArgumentException original = new IllegalArgumentException("provider unavailable");
        String result = CallbackInvoker.call(() -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            throw original;
        }, failure -> {
            assertThat(failure).isSameAs(original);
            return "fallback";
        });
        assertThat(result).isEqualTo("fallback");
        assertThatThrownBy(() -> CallbackInvoker.run(() -> {
            throw original;
        }, failure -> {
            throw failure;
        })).isSameAs(original);
    }

    @Test
    void errorsNeverBecomeFallbackResults() {
        AssertionError error = new AssertionError("fatal");
        assertThatThrownBy(() -> CallbackInvoker.call(() -> {
            throw error;
        }, failure -> "fallback")).isSameAs(error);
    }
}
