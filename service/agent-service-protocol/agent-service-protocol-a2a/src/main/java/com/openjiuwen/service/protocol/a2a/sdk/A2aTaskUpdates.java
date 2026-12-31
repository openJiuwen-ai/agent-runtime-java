/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_SUBMITTED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;

import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.internal.CallbackInvoker;

import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AServerException;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.UnsupportedOperationError;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/** One serial writer per live task. Only the SDK store holds the actual snapshot. */
final class A2aTaskUpdates {
    private static final int BUFFER_LIMIT = 256;
    private static final int MAX_ANSWER_CHARS = 1024 * 1024;

    final String id;
    final String session;
    final TrustedSubject owner;
    private final TaskStore store;
    private final Consumer<A2aTaskUpdates> retire;
    private final List<Sinks.Many<StreamingEventKind>> observers = new ArrayList<>();
    private final Target target;
    private String messageId;
    private String run;
    private long last = -1;
    private boolean isExternal;
    private boolean isFailed;
    private boolean isTerminal;
    private TaskState closing;
    private StringBuilder chunks;
    private Sinks.Many<StreamingEventKind> sender;
    private boolean isReplying = true;
    private boolean isReserved;
    private int readers;

    A2aTaskUpdates(String id, String session, TrustedSubject owner, String goal, TaskStore store,
            Consumer<A2aTaskUpdates> retire) {
        this.id = id;
        this.session = session;
        this.owner = owner;
        this.store = store;
        this.retire = retire;
        this.target = goal == null ? Target.none() : Target.goal(goal);
    }

    static Sinks.Many<StreamingEventKind> channel() {
        return Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(BUFFER_LIMIT));
    }

    static void offer(Sinks.Many<StreamingEventKind> channel, StreamingEventKind event) {
        Sinks.EmitResult result = channel.tryEmitNext(event);
        if (result == Sinks.EmitResult.FAIL_OVERFLOW || result == Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER) {
            channel.tryEmitError(Exceptions.failWithOverflow());
        }
    }

    synchronized boolean failed() {
        return isFailed;
    }

    synchronized Task snapshot() {
        Task current = store.get(id);
        if (current == null || !session.equals(current.contextId())) {
            throw new TaskNotFoundError();
        }
        return current;
    }

    /**
     * Register at exactly the sequence represented by the snapshot. No transport work under the lock.
     *
     * @return current task snapshot followed by subsequent updates
     */
    synchronized Flux<StreamingEventKind> observe() {
        Task current = snapshot();
        if (current.status().state().isFinal() || isFailed) {
            throw new UnsupportedOperationError();
        }
        var observer = channel();
        observers.add(observer);
        return Flux.<StreamingEventKind>just(current)
                .concatWith(observer.asFlux().publishOn(Schedulers.parallel(), 1))
                .doFinally(signal -> detach(observer));
    }

    private synchronized void detach(Sinks.Many<StreamingEventKind> observer) {
        observers.remove(observer);
        releaseIfIdle();
    }

    synchronized void reserve(Task expected) {
        if (isReserved || closing != null || isExternal || isTerminal || isFailed || !snapshot().equals(expected)) {
            throw new InvalidParamsError("Task has changed. Read GetTask");
        }
        isReserved = true;
    }

    synchronized void release() {
        isReserved = false;
        sender = null;
        releaseIfIdle();
    }

    synchronized void retain() {
        readers++;
    }

    synchronized void leave() {
        readers--;
        releaseIfIdle();
    }

    private void releaseIfIdle() {
        if ((isTerminal || isFailed) && observers.isEmpty() && readers == 0 && !isReserved) {
            retire.accept(this);
        }
    }

    /**
     * Called only after admission. No question or history is mutated on a rejected input.
     *
     * @param message admitted user message
     * @param previous task snapshot used for admission, or {@code null} for a new task
     * @param stream sink for the current sender
     */
    synchronized void begin(Message message, Task previous, Sinks.Many<StreamingEventKind> stream) {
        Task current = store.get(id);
        if (isFailed || isTerminal || !Objects.equals(previous, current)) {
            throw new InvalidParamsError("Task has changed. Read GetTask");
        }
        isReserved = true;
        sender = stream;
        isExternal = false;
        chunks = null;
        if (current == null) {
            TaskStatusUpdateEvent submitted = A2aTaskMapper.status(id, session, TASK_STATE_SUBMITTED, target, null);
            write(Task.builder().id(id).contextId(session).history(List.of(message))
                    .status(submitted.status()).metadata(submitted.metadata()).build());
        } else {
            // Move the old question to history and mark the task working in a single SDK save.
            TaskStatusUpdateEvent resumed = A2aTaskMapper.status(id, session, TASK_STATE_WORKING, target, null);
            Task working = Task.builder(current)
                    .status(new TaskStatus(TASK_STATE_WORKING, current.status().message(), null))
                    .metadata(resumed.metadata()).build();
            CallbackInvoker.run(() -> {
                new TaskManager(id, session, store, null).updateWithMessage(message, working);
            }, failure -> {
                fail(failure);
                throw failure;
            });
            publish(resumed);
        }
        messageId = message.messageId();
    }

    synchronized Task finish() {
        if (isFailed) {
            throw new IllegalStateException("Task update unconfirmed");
        }
        return CallbackInvoker.call(() -> {
            if (!isTerminal && closing != null) {
                throw new IllegalStateException("Run output not confirmed");
            }
            Task current = snapshot();
            // Short turns may skip RUNNING. Let a following close win over an intermediate update.
            if (last >= 0 && current.status().state() == TASK_STATE_SUBMITTED) {
                status(TASK_STATE_WORKING, null);
                return snapshot();
            }
            return current;
        }, failure -> {
            fail(failure);
            throw failure;
        });
    }

    synchronized void accept(OutputEvent event) {
        if (isFailed || isTerminal || event.sequence() <= last || !Objects.equals(target.goalId(), event.goalId())) {
            return;
        }
        last = event.sequence();
        // The snapshot and its observers follow the whole goal. A send stream follows one input only.
        isReplying = messageId.equals(event.messageId());
        try {
            CallbackInvoker.run(() -> apply(event), this::fail);
        } finally {
            isReplying = true;
        }
    }

    private void apply(OutputEvent event) {
        Object value = event.payload();
        switch (event.type()) {
            case RUN_STATE -> run(event, RunState.class.cast(value));
            case GOAL_STATE -> goal(GoalStateChange.class.cast(value));
            case PROGRESS -> {
                if (value instanceof String text) {
                    status(TASK_STATE_WORKING, text);
                }
            }
            case MESSAGE -> display(value);
            case ARTIFACT -> {
                if (value instanceof String text) {
                    artifact("artifact", text);
                }
            }
            case CUSTOM -> {
                if (value instanceof Map<?, ?> map && "service_recommendation".equals(map.get("event"))
                        && map.get("content") instanceof String text) {
                    artifact("service_recommendation", text);
                }
            }
            case INTERACTION_REQUIRED -> question(value);
            case CLARIFICATION_REQUIRED -> status(TASK_STATE_INPUT_REQUIRED, Clarification.class.cast(value)
                    .question());
            case RESULT -> result(value);
            case ERROR -> {
                if (target.goalId() == null) {
                    status(TASK_STATE_FAILED, "Execution failed");
                    return;
                }
                if (value instanceof RuntimeError error && RuntimeErrorCode.EXECUTION_FAILED.equals(error.code())
                        && run == null && !isExternal) {
                    status(TASK_STATE_WORKING, "Last execution failed");
                }
            }
            case REMOTE_CALL -> {
                // Do not expose internal routing.
                return;
            }
        }
    }

    private void run(OutputEvent event, RunState state) {
        if (state == RunState.RUNNING) {
            run = event.runId();
            isExternal = false;
            chunks = null;
            if (snapshot().status().state() != TASK_STATE_WORKING) {
                status(TASK_STATE_WORKING, null);
            }
            return;
        }
        if (run != null && !event.runId().equals(run)) {
            return;
        }
        run = null;
        if (closing != null) {
            status(closing, null);
            return;
        }
        if (state == RunState.FAILED || state == RunState.CANCELLED) {
            // A stopped run can be followed by a pause/control on the still-open goal.
            boolean isCanceled = state == RunState.CANCELLED;
            if (target.goalId() == null) {
                status(isCanceled ? TASK_STATE_CANCELED : TASK_STATE_FAILED, isCanceled ? null : "Execution failed");
            } else {
                status(TASK_STATE_WORKING, isCanceled ? "Run stopped" : "Last execution failed");
            }
        }
    }

    private void goal(GoalStateChange change) {
        if (!id.equals(change.goalId())) {
            return;
        }
        isExternal = change.kind() == GoalStateChange.Kind.WAITING
                && change.waitReason() == GoalWaitReason.EXTERNAL_RESULT;
        if (change.kind() == GoalStateChange.Kind.CLOSED) {
            closing = switch (Objects.requireNonNull(change.closeReason())) {
                case COMPLETED -> TASK_STATE_COMPLETED;
                case CANCELLED -> TASK_STATE_CANCELED;
                case CANNOT_CONTINUE -> TASK_STATE_FAILED;
            };
            // Close immediately when idle, otherwise publish the final artifact before the terminal state.
            if (run == null) {
                status(closing, null);
            }
            return;
        }
        if (isExternal) {
            status(TASK_STATE_WORKING, "Waiting for external result");
        }
        if (change.kind() == GoalStateChange.Kind.SUSPENDED) {
            status(TASK_STATE_WORKING, "Suspended");
        }
    }

    private void display(Object value) {
        if (value instanceof Map<?, ?> fields && "message".equals(fields.get("event"))
                && fields.get("content") instanceof String message && !message.isBlank()) {
            artifact("message", message);
            return;
        }
        String text = OutputEvent.answerChunk(value).orElse("");
        if (text.isEmpty()) {
            return;
        }
        if (chunks == null) {
            chunks = new StringBuilder();
        }
        if (text.length() > MAX_ANSWER_CHARS - chunks.length()) {
            throw new IllegalStateException("Answer limit exceeded");
        }
        chunks.append(text);
        artifact("answer", text);
    }

    private void result(Object value) {
        if (value instanceof String text && !text.isEmpty()) {
            String suffix = chunks != null && text.startsWith(chunks.toString()) ? text.substring(chunks.length())
                    : text;
            if (!suffix.isEmpty()) {
                artifact("answer", suffix);
            }
        }
        chunks = null;
        isExternal = false;
        if (target.goalId() == null) {
            status(TASK_STATE_COMPLETED, null);
        }
    }

    private void question(Object value) {
        Map<?, ?> fields = value instanceof Map<?, ?> map ? map : Map.of();
        String text = value instanceof String question ? question
                : A2aTaskMapper.text(fields, "message", "question", "content");
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("No public question");
        }
        isExternal = false;
        chunks = null;
        Target pending = new Target(target.goalId(), null, A2aTaskMapper.text(fields, "interactionId",
                "interaction_id"),
                A2aTaskMapper.text(fields, "operationId", "operation_id"));
        write(A2aTaskMapper.status(id, session, TASK_STATE_INPUT_REQUIRED, pending, text));
    }

    private void artifact(String name, String text) {
        write(A2aTaskMapper.artifact(id, session, name, text));
    }

    private void status(TaskState state, String text) {
        write(A2aTaskMapper.status(id, session, state, target, text));
    }

    private void write(StreamingEventKind update) {
        try {
            new TaskManager(id, session, store, null).process(update, false);
        } catch (A2AServerException failure) {
            throw new IllegalStateException("Task update unconfirmed", failure);
        }
        publish(update);
    }

    private void publish(StreamingEventKind update) {
        isTerminal = update instanceof TaskStatusUpdateEvent status && status.isFinal();
        if (sender != null && isReplying) {
            offer(sender, update);
        }
        for (var observer : List.copyOf(observers)) {
            offer(observer, update);
            if (isTerminal) {
                observer.tryEmitComplete();
            }
        }
        releaseIfIdle();
    }

    synchronized void fail(Throwable failure) {
        isFailed = true;
        chunks = null;
        if (sender != null) {
            sender.tryEmitError(failure);
        }
        List.copyOf(observers).forEach(observer -> observer.tryEmitError(failure));
        releaseIfIdle();
    }
}
