/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.openjiuwen.service.e2a.bridge.HandlerResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Tests how a connect that waits for its user ends.
 *
 * @since 2026-12-29
 */
@Timeout(20)
class McpConnectAttemptsTest {
    private static final Path DIRECTORY = Path.of("user");
    private static final Duration LONG = Duration.ofMinutes(5);

    private final McpConnectAttempts attempts = new McpConnectAttempts();
    private final CountDownLatch waiting = new CountDownLatch(1);
    private final ThreadPoolExecutor threads = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), task -> new Thread(task, "attempts-test"));

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void isWithdrawnWithin_withdrawn_isTrue() throws Exception {
        CompletableFuture<HandlerResult> answer = waitForLogin();

        attempts.withdraw(DIRECTORY, "demo");

        assertThat(answer.get(10, TimeUnit.SECONDS).getResult()).isEqualTo(Map.of("withdrawn", true, "kept", false));
    }

    @Test
    void isWithdrawnWithin_interrupted_isTrueAndKeepsTheStatus() throws Exception {
        CompletableFuture<HandlerResult> answer = waitForLogin();

        // Interrupts the running task.
        threads.shutdownNow();

        assertThat(answer.get(10, TimeUnit.SECONDS).getResult()).isEqualTo(Map.of("withdrawn", true, "kept", true));
    }

    private CompletableFuture<HandlerResult> waitForLogin() throws InterruptedException {
        CompletableFuture<HandlerResult> answer = new CompletableFuture<>();
        threads.execute(() -> answer.complete(attempts.run(DIRECTORY, "demo", true, own -> {
            waiting.countDown();
            boolean isWithdrawn = own.isWithdrawnWithin(LONG);
            return HandlerResult.ok(Map.of("withdrawn", isWithdrawn, "kept",
                    Thread.currentThread().isInterrupted()));
        }, () -> fail("The attempt ended without an answer"))));
        waiting.await();
        return answer;
    }
}
