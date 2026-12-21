/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.protocol.a2a.storage.GuardedTaskStore;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.goal.GoalWaitReason;

import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;

/** One source of task updates per send. HTTP subscribers only observe SDK queues. */
final class A2aTaskUpdates implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(A2aTaskUpdates.class);
    private final RuntimeEngine engine;
    private final GuardedTaskStore store;
    private final QueueManager queues;
    private final Map<String, Disposable.Swap> observations = new ConcurrentHashMap<>();

    A2aTaskUpdates(RuntimeEngine engine, GuardedTaskStore store, QueueManager queues) {
        this.engine = engine;
        this.store = store;
        this.queues = queues;
    }

    /** Hand off only a known external wait. The replay cursor covers the registration interval. */
    void observe(Delivery delivery) {
        if (!delivery.background || delivery.finished || delivery.goal == null || delivery.last < 0) {
            return;
        }
        InboundMessage source = delivery.source;
        String taskId = delivery.taskId;
        SubscriptionRequest request = new SubscriptionRequest(source.agentId(), delivery.goal, null,
                delivery.last, source.subject());
        Disposable.Swap handle = Disposables.swap();
        if (observations.putIfAbsent(taskId, handle) != null) {
            return;
        }
        handle.update(engine.subscribe(request)
                .filter(event -> source.messageId().equals(event.messageId()) && delivery.goal.equals(event.goalId()))
                .publishOn(Schedulers.boundedElastic(), 1)
                .takeUntil(event -> delivery.accept(event, update -> {
                    EventQueue queue = queues.get(taskId);
                    if (queue == null) {
                        throw new IllegalStateException("SDK queue unavailable");
                    }
                    queue.enqueueEvent(update);
                }))
                .doFinally(signal -> observations.remove(taskId, handle))
                .subscribe(ignored -> { }, failure -> log.warn("A2A observation unconfirmed: {}",
                        failure.getClass().getSimpleName())));
    }

    @Override
    public void close() {
        observations.values().forEach(Disposable::dispose);
        observations.clear();
    }

    /** Per-input association and sequence, never shared by concurrent tasks on the same goal. */
    final class Delivery {
        private final String taskId;
        private final InboundMessage source;
        private String goal;
        private long last = -1;
        private boolean background;
        private boolean finished;
        private boolean working;

        Delivery(String taskId, InboundMessage source) {
            this.taskId = taskId;
            this.source = source;
            goal = source.target().goalId();
        }

        boolean accept(OutputEvent event, Consumer<Event> enqueue) {
            if (finished || event.sequence() <= last
                    || event.messageId() != null && !source.messageId().equals(event.messageId())
                    || goal != null && !goal.equals(event.goalId())) {
                return finished;
            }
            last = event.sequence();
            goal = event.goalId();
            Object payload = event.payload();
            switch (event.type()) {
                case RUN_STATE -> {
                    if (payload == RunState.RUNNING && !working) {
                        status(TASK_STATE_WORKING, null, enqueue);
                    } else if (payload == RunState.CANCELLED) {
                        status(TASK_STATE_CANCELED, null, enqueue);
                    } else if (payload == RunState.FAILED) {
                        status(TASK_STATE_FAILED, "Execution failed", enqueue);
                    }
                }
                case GOAL_STATE -> {
                    if (payload instanceof GoalStateChange change && change.kind() == GoalStateChange.Kind.WAITING
                            && change.waitReason() == GoalWaitReason.EXTERNAL_RESULT) {
                        background = true;
                        status(TASK_STATE_WORKING, "Waiting for external result", enqueue);
                    } else if (!working) {
                        status(TASK_STATE_WORKING, null, enqueue);
                    }
                }
                case PROGRESS -> {
                    if (payload instanceof String text) {
                        status(TASK_STATE_WORKING, text, enqueue);
                    }
                }
                case MESSAGE -> {
                    // Display deltas are delivered live. Only the unseen part is saved on RESULT.
                    String text = A2aTaskMapper.displayText(payload);
                    if (text != null && !text.isEmpty()) {
                        if (payload instanceof Map<?, ?> fields && "message".equals(fields.get("event"))) {
                            artifact("message", text, enqueue);
                        } else {
                            chunk(text, enqueue);
                        }
                    }
                }
                case ARTIFACT -> {
                    if (payload instanceof String text) {
                        artifact("artifact", text, enqueue);
                    }
                }
                case CUSTOM -> {
                    if (payload instanceof Map<?, ?> map && "service_recommendation".equals(map.get("event"))
                            && map.get("content") instanceof String text) {
                        artifact("service_recommendation", text, enqueue);
                    }
                }
                case INTERACTION_REQUIRED -> {
                    Map<?, ?> fields = payload instanceof Map<?, ?> map ? map : Map.of();
                    String question = payload instanceof String value ? value
                            : A2aTaskMapper.text(fields, "message", "question", "content");
                    if (question == null || question.isBlank()) {
                        throw new IllegalStateException("No public question");
                    }
                    Target target = new Target(goal, null, A2aTaskMapper.text(fields, "interactionId", "interaction_id"),
                            A2aTaskMapper.text(fields, "operationId", "operation_id"));
                    write(A2aTaskMapper.status(taskId, source.sessionId(), TASK_STATE_INPUT_REQUIRED, target, question),
                            enqueue);
                    finished = true;
                }
                case CLARIFICATION_REQUIRED -> {
                    Clarification question = (Clarification) payload;
                    status(TASK_STATE_INPUT_REQUIRED, question.question(), enqueue);
                }
                case ERROR -> status(TASK_STATE_FAILED, "Execution failed", enqueue);
                case RESULT -> {
                    String text = A2aTaskMapper.answer(payload);
                    if (text != null && !text.isEmpty() && !text.contentEquals(chunks)) {
                        String remaining = !chunks.isEmpty() && text.startsWith(chunks.toString())
                                ? text.substring(chunks.length()) : text;
                        artifact("answer", remaining, enqueue);
                    }
                    status(TASK_STATE_COMPLETED, null, enqueue);
                }
                case REMOTE_CALL -> {
                    // Internal routing is never a client event or proof of completion.
                }
            }
            return finished;
        }

        private final StringBuilder chunks = new StringBuilder();

        private void chunk(String text, Consumer<Event> enqueue) {
            if (text.length() > 1024 * 1024 - chunks.length()) {
                throw new IllegalStateException("Answer limit exceeded");
            }
            chunks.append(text);
            artifact("answer", text, enqueue);
        }

        private void artifact(String name, String text, Consumer<Event> enqueue) {
            write(A2aTaskMapper.artifact(taskId, source.sessionId(), name, text), enqueue);
        }

        private void status(TaskState state, String text, Consumer<Event> enqueue) {
            write(A2aTaskMapper.status(taskId, source.sessionId(), state,
                    goal == null ? Target.none() : Target.goal(goal), text), enqueue);
            working = true;
            finished = state.isFinal() || state.isInterrupted();
        }

        private void write(Event event, Consumer<Event> enqueue) {
            store.deliver(taskId, event, current -> current != null && sameGoal(current), enqueue);
        }

        private boolean sameGoal(Task current) {
            String recorded = A2aTaskMapper.binding(current).goalId();
            return recorded == null || Objects.equals(recorded, goal);
        }

        /** A rejected reply must not consume or resurrect a question. */
        void rejected(Task original, Task appended, Consumer<Event> enqueue) {
            if (last >= 0) {
                // A delivery failure after execution started is not an admission rejection.
                throw new IllegalStateException("Execution already emitted events");
            }
            if (original == null) {
                status(TaskState.TASK_STATE_REJECTED, "Input rejected", enqueue);
                return;
            }
            Message question = original.status().message();
            Message restored = question == null ? null
                    : Message.builder(question).metadata(Map.of("inputStatus", "REJECTED")).build();
            TaskStatus status = new TaskStatus(original.status().state(), restored, null);
            TaskStatusUpdateEvent notice = new TaskStatusUpdateEvent(taskId, status, source.sessionId(),
                    original.metadata());
            store.deliver(taskId, notice, latest -> Objects.equals(latest, appended), enqueue);
        }
    }
}
