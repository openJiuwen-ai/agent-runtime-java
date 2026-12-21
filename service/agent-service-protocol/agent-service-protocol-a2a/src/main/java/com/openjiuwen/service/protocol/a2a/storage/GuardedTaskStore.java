/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.storage;

import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.events.MainEventBusProcessorCallback;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.UnsupportedOperationError;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Single-process guard around the one SDK TaskStore. Only owner and transient coordination
 * data live here. All task state, including current goal and question, comes from the delegate.
 *
 * <p>SDK 1.0 appends replies synchronously, then executes on another thread. Its event processor
 * performs a separate asynchronous read-modify-write. Reserve before the former reads, release at
 * its save, and drain each event at the processor callback, not at enqueue or a SUBMITTED save.
 */
public final class GuardedTaskStore implements TaskStore, TaskStateProvider, MainEventBusProcessorCallback {
    private static final int ACK_SECONDS = 5;
    private final TaskStore delegate;
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    private final Consumer<String> finalized;

    public GuardedTaskStore(TaskStore delegate, Consumer<String> finalized) {
        this.delegate = Objects.requireNonNull(delegate);
        this.finalized = finalized;
    }

    /** The SDK assigned this id. Client-supplied ids cannot claim an existing task. */
    public void claim(String id, TrustedSubject owner) {
        if (delegate.get(id) != null || slots.putIfAbsent(id, new Slot(owner)) != null) {
            throw new InvalidParamsError("Task already exists");
        }
    }

    public Task owned(String id, TrustedSubject owner) {
        Slot slot = slots.get(id);
        if (slot == null || !slot.owner.equals(owner)) {
            throw new TaskNotFoundError();
        }
        Task task = get(id);
        if (task == null) {
            throw new TaskNotFoundError();
        }
        return task;
    }

    /** Recheck the snapshot after in-flight events have drained, before SDK initMessageSend. */
    public Reservation reserve(Task expected, TrustedSubject owner) {
        Slot slot = slot(expected.id());
        synchronized (slot) {
            slot.drain();
            Task latest = owned(expected.id(), owner);
            if (latest.status().state().isFinal() || !latest.equals(expected)) {
                throw new InvalidParamsError("Task changed. Read GetTask before replying");
            }
            if (slot.initializing != null || slot.executing) {
                throw new UnsupportedOperationError(null, "Another request is active for this task", null);
            }
            slot.initializing = Thread.currentThread();
            slot.executing = true;
            return new Reservation(slot);
        }
    }

    /** Marks the end of one send. Execution and subscription never hold a store lock. */
    public void finishSend(String id) {
        Slot slot = slot(id);
        synchronized (slot) {
            slot.executing = false;
            slot.notifyAll();
        }
    }

    /**
     * Submit a single update through the SDK and confirm its actual save. A failed check never
     * enqueues the event. No thread holds the slot monitor while waiting for the processor.
     */
    public void deliver(String id, Event update, Predicate<Task> stillCurrent, Consumer<Event> enqueue) {
        Slot slot = slot(id);
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        synchronized (slot) {
            slot.drain();
            Task before = get(id);
            if (slot.initializing != null || before != null && before.status().state().isFinal()
                    || !stillCurrent.test(before)) {
                throw new IllegalStateException("Task is not writable at this position");
            }
            slot.pending = update;
            slot.ack = done;
        }
        try {
            enqueue.accept(update);
        } catch (RuntimeException error) {
            processed(slot, null);
            throw error;
        }
        try {
            if (!done.get(ACK_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("SDK did not persist the expected task update");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for task update", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unknown) {
            // Leave pending in place until the processor actually finishes. Never retry a side effect.
            throw new IllegalStateException("Task update unconfirmed", unknown);
        }
    }

    @Override
    public void onEventProcessed(String taskId, Event event) {
        Slot slot = slots.get(taskId);
        if (slot != null) {
            processed(slot, event);
        }
    }

    private void processed(Slot slot, Event event) {
        synchronized (slot) {
            if (slot.pending == null) {
                return;
            }
            boolean saved = false;
            try {
                saved = slot.pending == event && matches(event);
            } finally {
                slot.ack.complete(saved);
                slot.pending = null;
                slot.ack = null;
                slot.notifyAll();
            }
        }
    }

    private boolean matches(Event event) {
        if (event instanceof TaskStatusUpdateEvent status) {
            Task saved = get(status.taskId());
            return saved != null && saved.status().equals(status.status()) && (status.metadata() == null
                    || saved.metadata() != null && saved.metadata().entrySet().containsAll(status.metadata().entrySet()));
        }
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            Task saved = get(artifact.taskId());
            return saved != null && saved.artifacts().contains(artifact.artifact());
        }
        return event instanceof Task task && task.equals(get(task.id()));
    }

    @Override
    public void onTaskFinalized(String id) {
        finalized.accept(id);
    }

    @Override
    public void save(Task task, boolean replicated) {
        Slot slot = slot(task.id());
        synchronized (slot) {
            boolean appending = slot.initializing == Thread.currentThread();
            if (!appending && slot.pending == null) {
                throw new IllegalStateException("Unreserved task write");
            }
            Task current = get(task.id());
            if (current != null && (current.status().state().isFinal()
                    || !current.contextId().equals(task.contextId())
                    || !task.artifacts().containsAll(current.artifacts())
                    || task.history().size() < current.history().size())) {
                throw new IllegalStateException("Stale task write");
            }
            delegate.save(task, replicated);
            if (appending) {
                slot.initializing = null;
                slot.notifyAll();
            }
        }
    }

    @Override
    public Task get(String id) {
        return delegate.get(id);
    }

    @Override
    public void delete(String id) {
        Slot slot = slot(id);
        synchronized (slot) {
            if (slot.executing || slot.pending != null) {
                throw new IllegalStateException("Task still in use");
            }
            delegate.delete(id);
            slots.remove(id, slot);
        }
    }

    @Override
    public ListTasksResult list(ListTasksParams params) {
        return delegate.list(params);
    }

    @Override
    public boolean isTaskActive(String id) {
        Task task = get(id);
        return task != null && !task.status().state().isFinal();
    }

    @Override
    public boolean isTaskFinalized(String id) {
        Task task = get(id);
        return task != null && task.status().state().isFinal();
    }

    private Slot slot(String id) {
        Slot slot = slots.get(id);
        if (slot == null) {
            throw new TaskNotFoundError();
        }
        return slot;
    }

    private static final class Slot {
        private final TrustedSubject owner;
        private Thread initializing;
        private boolean executing = true;
        private Event pending;
        private CompletableFuture<Boolean> ack;

        Slot(TrustedSubject owner) {
            this.owner = owner;
        }

        void drain() {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(ACK_SECONDS);
            while (pending != null || initializing != null) {
                long remaining = until - System.nanoTime();
                if (remaining <= 0) {
                    throw new UnsupportedOperationError(null, "Task busy. Read GetTask", null);
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for task", interrupted);
                }
            }
        }
    }

    /** Covers an SDK initialization failure before updateWithMessage could save. */
    public static final class Reservation implements AutoCloseable {
        private final Slot slot;

        private Reservation(Slot slot) {
            this.slot = slot;
        }

        @Override
        public void close() {
            synchronized (slot) {
                if (slot.initializing == Thread.currentThread()) {
                    slot.initializing = null;
                    slot.executing = false;
                    slot.notifyAll();
                }
            }
        }
    }
}
