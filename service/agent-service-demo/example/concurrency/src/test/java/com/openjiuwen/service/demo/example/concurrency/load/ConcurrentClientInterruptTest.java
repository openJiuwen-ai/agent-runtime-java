/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.concurrency.load;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Verifies that interrupted HTTP calls leave cancellation visible to the caller.
 */
class ConcurrentClientInterruptTest {
    private static final String BASE_URL = "http://127.0.0.1:1";

    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @Test
    void queryPreservesInterrupt() {
        QueryConcurrentClient client = new QueryConcurrentClient(BASE_URL, TIMEOUT);
        assertInterruptedFailure(() -> client.skillEcho("session", "token", false).isSuccess());
    }

    @Test
    void queryHealthPreservesInterrupt() {
        QueryConcurrentClient client = new QueryConcurrentClient(BASE_URL, TIMEOUT);
        assertInterruptedFailure(client::healthReady);
    }

    @Test
    void a2aPreservesInterrupt() {
        A2aConcurrentClient client = new A2aConcurrentClient(BASE_URL, TIMEOUT);
        assertInterruptedFailure(() -> client.sendStreamingMessage("context", "hello").isSuccess());
    }

    @Test
    void a2aHealthPreservesInterrupt() {
        A2aConcurrentClient client = new A2aConcurrentClient(BASE_URL, TIMEOUT);
        assertInterruptedFailure(client::healthReady);
    }

    private static void assertInterruptedFailure(BooleanSupplier operation) {
        Thread.currentThread().interrupt();
        try {
            boolean success = operation.getAsBoolean();
            boolean interrupted = Thread.currentThread().isInterrupted();
            assertThat(success).isFalse();
            assertThat(interrupted).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
