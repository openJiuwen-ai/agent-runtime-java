/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueClosedException;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;

/**
 * Skips task state lookup when queue cleanup has already removed the queue, and
 * wakes blocked child-queue consumers shortly after the queue is closed so the
 * initial non-streaming response observes the persisted waiting task snapshot.
 *
 * @since 0.1.5
 */
public final class A2AInMemoryQueueManager extends InMemoryQueueManager {
    private static final long DEQUEUE_SLICE_MS = 20L;

    public A2AInMemoryQueueManager(TaskStateProvider taskStateProvider, MainEventBus mainEventBus) {
        super(taskStateProvider, mainEventBus);
    }

    @Override
    public EventQueue createOrTap(String taskId) {
        return new CloseWakeChildQueue(super.createOrTap(taskId));
    }

    @Override
    public Runnable getCleanupCallback(String taskId) {
        Runnable cleanup = super.getCleanupCallback(taskId);
        return () -> {
            // SDK close(taskId) removes the queue before invoking its close callbacks.
            if (get(taskId) != null) {
                cleanup.run();
            }
        };
    }

    /**
     * Child-queue delegate that rechecks close state in short slices while polling, so a
     * graceful close terminates the SDK event consumer promptly instead of waiting for the
     * full SDK poll timeout or the next unrelated event.
     */
    public static final class CloseWakeChildQueue extends EventQueue {
        private final EventQueue raw;

        private final EventQueue boundMainQueue;

        CloseWakeChildQueue(EventQueue raw) {
            this.raw = raw;
            this.boundMainQueue = parentOf(raw);
        }

        private static EventQueue parentOf(EventQueue raw) {
            try {
                Field parentField = raw.getClass().getDeclaredField("parent");
                parentField.setAccessible(true);
                Object parent = parentField.get(raw);
                if (parent instanceof EventQueue queue) {
                    return queue;
                }
            } catch (ReflectiveOperationException | SecurityException ignored) {
                // Fall back to the child queue itself when the SDK layout is unavailable.
            }
            return raw;
        }

        /**
         * Returns the bound main queue in-flight size for safe drain decisions.
         *
         * @return bound main queue size
         */
        public int drainSize() {
            return boundMainQueue.size();
        }

        @Override
        public void awaitQueuePollerStart() throws InterruptedException {
            raw.awaitQueuePollerStart();
        }

        @Override
        public void signalQueuePollerStarted() {
            raw.signalQueuePollerStarted();
        }

        @Override
        public void enqueueItem(EventQueueItem item) {
            raw.enqueueItem(item);
        }

        @Override
        public void enqueueLocalOnly(EventQueueItem item) {
            raw.enqueueLocalOnly(item);
        }

        @Override
        public EventQueue tap() {
            return raw.tap();
        }

        @Override
        public EventQueueItem dequeueEventItem(int timeoutMs) throws EventQueueClosedException {
            if (timeoutMs <= 0) {
                return raw.dequeueEventItem(timeoutMs);
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                int sliceMs = (int) Math.max(1L, Math.min(remainingMs, DEQUEUE_SLICE_MS));
                EventQueueItem item = raw.dequeueEventItem(sliceMs);
                if (item != null) {
                    return item;
                }
                if (System.nanoTime() >= deadline) {
                    return null;
                }
            }
        }

        @Override
        public void taskDone() {
            raw.taskDone();
        }

        @Override
        public int size() {
            return raw.size();
        }

        @Override
        public int getQueueSize() {
            return raw.getQueueSize();
        }

        @Override
        public boolean isAwaitingFinalEvent() {
            return raw.isAwaitingFinalEvent();
        }

        @Override
        public void clearAwaitingFinalEvent() {
            raw.clearAwaitingFinalEvent();
        }

        @Override
        public void close() {
            raw.close();
        }

        @Override
        public void close(boolean isImmediate) {
            raw.close(isImmediate);
        }

        @Override
        public void close(boolean isImmediate, boolean isNotifyParent) {
            raw.close(isImmediate, isNotifyParent);
        }

        @Override
        public boolean isClosed() {
            return raw.isClosed();
        }
    }
}
