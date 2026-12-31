/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Tests that a wait ends with its reason, its limit or an interrupt, and that an interrupt stays visible.
 *
 * @since 2026-12-29
 */
@Timeout(20)
class InterruptibleWaitsTest {
    private static final Duration LONG = Duration.ofMinutes(5);
    private static final Duration SHORT = Duration.ofMillis(50);

    private final ThreadPoolExecutor threads = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), task -> new Thread(task, "waits-test"));

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void isDone_futureEndsLater_isTrue() {
        CompletableFuture<String> future = new CompletableFuture<>();
        threads.execute(() -> {
            InterruptibleWaits.pause(SHORT);
            future.complete("answer");
        });

        assertThat(InterruptibleWaits.isDone(future, LONG)).isTrue();
    }

    @Test
    void isDone_futureFailed_isTrue() {
        assertThat(InterruptibleWaits.isDone(CompletableFuture.failedFuture(new IllegalStateException()))).isTrue();
    }

    @Test
    void isDone_timeIsOver_isFalse() {
        CompletableFuture<String> future = new CompletableFuture<>();

        assertThat(InterruptibleWaits.isDone(future, SHORT)).isFalse();
        assertThat(InterruptibleWaits.isDone(future, Duration.ofMillis(-1))).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void isReached_conditionIsMetLater_isTrue() {
        AtomicInteger questions = new AtomicInteger();

        assertThat(InterruptibleWaits.isReached(() -> questions.incrementAndGet() == 3, LONG)).isTrue();
        assertThat(InterruptibleWaits.isReached(() -> false, SHORT)).isFalse();
    }

    @Test
    void pause_lastsTheWholeTime() {
        long start = System.nanoTime();

        InterruptibleWaits.pause(SHORT);

        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(SHORT.toNanos());
    }

    @Test
    void isDone_interrupted_endsAndKeepsTheStatus() throws Exception {
        assertEndsInterrupted(() -> InterruptibleWaits.isDone(new CompletableFuture<>()));
    }

    @Test
    void isReached_interrupted_endsAndKeepsTheStatus() throws Exception {
        assertEndsInterrupted(() -> InterruptibleWaits.isReached(() -> false, LONG));
    }

    private void assertEndsInterrupted(BooleanSupplier wait) throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Boolean> isEndedByInterrupt = new CompletableFuture<>();
        threads.execute(() -> {
            started.countDown();
            boolean isMet = wait.getAsBoolean();
            isEndedByInterrupt.complete(!isMet && Thread.currentThread().isInterrupted());
        });
        started.await();
        // Interrupts the running task.
        threads.shutdownNow();

        assertThat(isEndedByInterrupt.get(10, TimeUnit.SECONDS)).isTrue();
    }
}
