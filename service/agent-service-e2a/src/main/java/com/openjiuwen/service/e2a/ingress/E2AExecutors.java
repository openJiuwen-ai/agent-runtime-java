/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread pools of the protocol layer.
 *
 * <p>Every pool is an explicit {@link ThreadPoolExecutor} with a bounded queue and named daemon threads, as the
 * repository's concurrency rules require. A full queue rejects the task: ingress work fails fast rather than
 * growing without bound. The one exception is the keepalive {@linkplain #scheduler scheduler}, whose queue is
 * unbounded by design and holds one task per open stream.
 *
 * @since 2026-12-18
 */
public final class E2AExecutors {

    /** Tasks that may wait in one pool before further ones are rejected. */
    private static final int QUEUE_CAPACITY = 256;

    private E2AExecutors() {
    }

    /**
     * Create a fixed-size pool.
     *
     * @param prefix thread name prefix
     * @param size number of threads
     * @return the pool
     */
    public static ExecutorService fixedPool(String prefix, int size) {
        return fixedPool(prefix, size, QUEUE_CAPACITY);
    }

    /**
     * Create a fixed-size pool with its own queue bound.
     *
     * @param prefix thread name prefix
     * @param size number of threads
     * @param queueCapacity tasks that may wait before further ones are rejected
     * @return the pool
     */
    public static ExecutorService fixedPool(String prefix, int size, int queueCapacity) {
        return new ThreadPoolExecutor(size, size, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(queueCapacity),
                threadFactory(prefix), new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Create a single-thread scheduler for periodic housekeeping such as keepalive comments.
     *
     * <p>A {@link ScheduledThreadPoolExecutor} has an unbounded delayed queue by design, so the bounded queue
     * rule cannot apply to it. Callers must schedule a fixed number of tasks, one per open stream, which keeps
     * the queue proportional to the number of streams.
     *
     * @param prefix thread name prefix
     * @return the scheduler
     */
    public static ScheduledExecutorService scheduler(String prefix) {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, threadFactory(prefix));
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static ThreadFactory threadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
