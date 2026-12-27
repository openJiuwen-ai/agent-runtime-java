/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Writes a keepalive comment on a stream that has been idle for a while.
 *
 * <p>The gateway allows a long time before it times out reading a pod stream, but proxies and load balancers
 * between them may close a silent connection sooner. One comment line every idle period keeps the connection
 * open without carrying data: a line that starts with a colon is ignored by every SSE client.
 *
 * <p>The timer is reset each time a frame is written, so a busy stream never sends a comment. The comment is
 * written through the {@code onIdle} callback, which the stream owner uses to serialize the write with its
 * data frames.
 */
final class SseKeepalive {

    /** Idle time after which a comment is written, in milliseconds (design section 3.5). */
    static final long IDLE_MILLIS = 10_000L;

    private final ScheduledExecutorService scheduler;
    private final Runnable onIdle;
    private final long idleMillis;
    private ScheduledFuture<?> timer;
    private boolean isStopped;

    SseKeepalive(ScheduledExecutorService scheduler, Runnable onIdle) {
        this(scheduler, onIdle, IDLE_MILLIS);
    }

    SseKeepalive(ScheduledExecutorService scheduler, Runnable onIdle, long idleMillis) {
        this.scheduler = scheduler;
        this.onIdle = onIdle;
        this.idleMillis = idleMillis;
    }

    /**
     * Start the idle timer if it is not running. Does nothing when a timer is already armed or the keepalive
     * was stopped.
     */
    synchronized void start() {
        if (timer != null || isStopped) {
            return;
        }
        arm();
    }

    /**
     * Reset the idle timer: the stream just carried a frame.
     */
    synchronized void touch() {
        if (timer == null) {
            return;
        }
        timer.cancel(false);
        arm();
    }

    /**
     * Stop the timer. No further comment is written after this call.
     */
    synchronized void stop() {
        isStopped = true;
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
    }

    private void arm() {
        timer = scheduler.schedule(() -> {
            // The timer fires once per idle period; a comment does not count as activity, so re-arm unless the
            // stream was closed meanwhile.
            synchronized (SseKeepalive.this) {
                timer = null;
                if (isStopped) {
                    return;
                }
            }
            onIdle.run();
            synchronized (SseKeepalive.this) {
                if (timer == null && !isStopped) {
                    arm();
                }
            }
        }, idleMillis, TimeUnit.MILLISECONDS);
    }
}
