/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Waits that end at once when the thread is interrupted and leave its interrupted status set. The blocking methods of
 * the JDK clear the status, so every caller would have to set it again for the code that runs after it.
 *
 * @since 2026-12-29
 */
public final class InterruptibleWaits {
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private InterruptibleWaits() {
    }

    /**
     * Waits for the end of a future without a limit.
     *
     * @param future the future
     * @return true when it is done, false when the thread is interrupted
     */
    public static boolean isDone(CompletableFuture<?> future) {
        Thread waiting = Thread.currentThread();
        future.whenComplete((result, error) -> LockSupport.unpark(waiting));
        while (!future.isDone() && !waiting.isInterrupted()) {
            LockSupport.park(future);
        }
        return future.isDone();
    }

    /**
     * Waits for the end of a future.
     *
     * @param future the future
     * @param limit longest time to wait
     * @return true when it is done, false when the time is over or the thread is interrupted
     */
    public static boolean isDone(CompletableFuture<?> future, Duration limit) {
        Thread waiting = Thread.currentThread();
        future.whenComplete((result, error) -> LockSupport.unpark(waiting));
        return waitUntil(future::isDone, limit, Long.MAX_VALUE);
    }

    /**
     * Waits for a condition that nobody announces, so it is checked again and again.
     *
     * @param condition the condition
     * @param limit longest time to wait
     * @return true when it is met, false when the time is over or the thread is interrupted
     */
    public static boolean isReached(BooleanSupplier condition, Duration limit) {
        return waitUntil(condition, limit, POLL_NANOS);
    }

    /**
     * Lets time pass. Returns early when the thread is interrupted.
     *
     * @param time the time
     */
    public static void pause(Duration time) {
        waitUntil(() -> false, time, Long.MAX_VALUE);
    }

    private static boolean waitUntil(BooleanSupplier condition, Duration limit, long longestPark) {
        long end = System.nanoTime() + limit.toNanos();
        long left = limit.toNanos();
        boolean isReached = condition.getAsBoolean();
        while (!isReached && left > 0 && !Thread.currentThread().isInterrupted()) {
            // Can return at any time without a reason, so everything is checked again.
            LockSupport.parkNanos(Math.min(left, longestPark));
            isReached = condition.getAsBoolean();
            left = end - System.nanoTime();
        }
        return isReached;
    }
}
