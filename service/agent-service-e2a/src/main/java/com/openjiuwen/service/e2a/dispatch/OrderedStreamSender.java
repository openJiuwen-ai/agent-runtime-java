/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * A bounded first-in-first-out queue for the frames of one request.
 *
 * <p>Producers call {@link #execute} from any thread. Actions run one at a time on the given executor, in
 * submission order, so the frames of one request never overtake each other (design D5). Different requests use
 * different senders and may run concurrently.
 *
 * <p>An action that throws is logged and left behind; the actions queued after it still run, so a failed write
 * never swallows the closing frame of an answer.
 *
 * @since 2026-12-18
 */
final class OrderedStreamSender {

    private static final Logger log = LoggerFactory.getLogger(OrderedStreamSender.class);

    /** Most actions that may wait in the queue; further ones are rejected. */
    private static final int CAPACITY = 256;

    private final Executor executor;
    private final Queue<Runnable> pending = new ArrayDeque<>();
    private boolean isRunning;

    OrderedStreamSender(Executor executor) {
        this.executor = executor == null ? Runnable::run : executor;
    }

    /**
     * Queue one action. Runs it on the executor when no drain is in progress.
     *
     * @param action the action to run
     * @throws RejectedExecutionException when the queue is full or the executor refuses the drain
     */
    synchronized void execute(Runnable action) {
        if (pending.size() >= CAPACITY) {
            throw new RejectedExecutionException("stream consumer is too slow");
        }
        pending.add(action);
        if (!isRunning) {
            isRunning = true;
            try {
                executor.execute(this::drain);
            } catch (RuntimeException failure) {
                isRunning = false;
                pending.clear();
                throw failure;
            }
        }
    }

    private void drain() {
        while (true) {
            Runnable next;
            synchronized (this) {
                next = pending.poll();
                if (next == null) {
                    isRunning = false;
                    return;
                }
            }
            try {
                next.run();
            } catch (RuntimeException failure) {
                // One failed write must not cost the frames queued behind it, above all the closing frame.
                log.warn("frame write failed, {} frame(s) still queued", pending.size(), failure);
            }
        }
    }
}
