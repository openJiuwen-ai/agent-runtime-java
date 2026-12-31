/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.protocol.a2a.spi.A2aMessageCustomizer;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.StreamBinding;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.internal.CallbackInvoker;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One protocol store per agent. Engine executions are independent of HTTP clients.
 *
 * @since 0.1.6
 */
public final class A2aAgent implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(A2aAgent.class);
    private static final int RETIRED_TASK_LIMIT = 128;

    private final String agent;
    private final TaskStore store;
    private final RuntimeEngine engine;
    private final FineGrainedAuthorizer policy;
    private final A2aMessageCustomizer customizer;
    private final Map<String, A2aTaskUpdates> active = new ConcurrentHashMap<>();
    private final Map<String, Retired> retired = new LinkedHashMap<>();
    private final Disposable.Composite sources = Disposables.composite();

    public A2aAgent(String agent, TaskStore store, RuntimeEngine engine, FineGrainedAuthorizer policy,
            A2aMessageCustomizer customizer) {
        this.agent = agent;
        this.store = store;
        this.engine = engine;
        this.policy = policy;
        this.customizer = customizer;
    }

    /**
     * Checks the requested action against the task owner.
     *
     * @param owner authenticated owner of the task
     * @param action requested operation
     */
    public void check(TrustedSubject owner, String action) {
        if (!EntryAccess.allowed(policy, owner, "agent", action, Map.of("agentId", agent))) {
            throw new TaskNotFoundError();
        }
    }

    // Keep failure evidence in the same bounded window as ownership, never in the failed store.
    private record Retired(TrustedSubject owner, boolean hasFailed) {
    }

    /**
     * Checks ownership and permission before returning a stored task.
     *
     * @param subject authenticated caller
     * @param id identifier of the A2A task
     * @param action requested operation
     * @return stored snapshot after the access check
     */
    public Task authorize(TrustedSubject subject, String id, String action) {
        A2aTaskUpdates task;
        Retired previous;
        Task snapshot;
        synchronized (retired) {
            task = active.get(id);
            previous = task == null ? retired.get(id) : null;
            if (task == null && previous == null) {
                throw new TaskNotFoundError();
            }
            if (!subject.equals(task == null ? previous.owner() : task.owner)) {
                throw new TaskNotFoundError();
            }
            snapshot = task == null ? store.get(id) : null;
        }
        if (task != null) {
            snapshot = task.snapshot();
        }
        if (snapshot == null || !EntryAccess.allowed(policy, subject, "task", action,
                Map.of("agentId", agent, "taskId", id, "sessionId", snapshot.contextId()))) {
            throw new TaskNotFoundError();
        }
        if (task == null ? previous.hasFailed() : task.failed()) {
            throw new IllegalStateException("Task update unconfirmed");
        }
        return snapshot;
    }

    private void retire(A2aTaskUpdates task) {
        Retired entry = new Retired(task.owner, task.failed());
        synchronized (retired) {
            if (active.remove(task.id, task)) {
                retired.put(task.id, entry);
            }
            while (retired.size() > RETIRED_TASK_LIMIT) {
                String oldest = retired.keySet().iterator().next();
                store.delete(oldest);
                retired.remove(oldest);
            }
        }
    }

    /**
     * Reads a task with the requested history limit.
     *
     * @param params parameters of the A2A request
     * @param subject authenticated caller
     * @return authorized task snapshot with the requested history limit
     */
    public Task get(TaskQueryParams params, TrustedSubject subject) {
        return history(authorize(subject, params.id(), "read"), params.historyLength());
    }

    private static Task history(Task task, Integer length) {
        int size = task.history().size();
        if (length == null || length >= size) {
            return task;
        }
        return Task.builder(task).history(task.history().subList(size - length, size)).build();
    }

    /**
     * Sends a message and returns a task snapshot.
     *
     * @param params parameters of the A2A request
     * @param subject authenticated caller
     * @return snapshot returned for the submitted message
     */
    public Mono<Task> send(MessageSendParams params, TrustedSubject subject) {
        return invoke(params, subject, false).cast(Task.class).single();
    }

    /**
     * Sends a message and streams the events for this turn.
     *
     * @param params parameters of the A2A request
     * @param subject authenticated caller
     * @return events for the submitted turn
     */
    public Flux<StreamingEventKind> stream(MessageSendParams params, TrustedSubject subject) {
        return invoke(params, subject, true);
    }

    private Flux<StreamingEventKind> invoke(MessageSendParams params, TrustedSubject subject, boolean isStreaming) {
        return Flux.defer(() -> {
            check(subject, "send");
            MessageSendParams input = customizer == null ? params : customizer.onRequest(agent, subject, params);
            return new Call(input, subject, isStreaming).start();
        });
    }

    /**
     * Observes an existing task starting with its current snapshot.
     *
     * @param params parameters of the A2A request
     * @param subject authenticated caller
     * @return current task and subsequent updates
     */
    public Flux<StreamingEventKind> subscribe(TaskIdParams params, TrustedSubject subject) {
        return Flux.defer(() -> {
            checkSubscription(subject, params.id());
            A2aTaskUpdates task = active.get(params.id());
            if (task == null) {
                throw new UnsupportedOperationError();
            }
            return task.observe().doOnNext(event -> checkSubscription(subject, params.id()));
        });
    }

    private void checkSubscription(TrustedSubject subject, String id) {
        Task task = authorize(subject, id, "subscribe");
        String goal = A2aTaskMapper.binding(task).goalId();
        if (goal != null && !EntryAccess.allowed(policy, subject, "goal", "subscribe",
                Map.of("agentId", agent, "sessionId", task.contextId(), "goalId", goal))) {
            throw new TaskNotFoundError();
        }
    }

    /**
     * The same bound goal may progress through a different entry while every HTTP client is offline.
     *
     * @param event event to process
     */
    private void project(OutputEvent event) {
        A2aTaskUpdates task = active.get(event.goalId());
        if (task != null) {
            task.accept(event);
        }
    }

    @Override
    public void close() {
        sources.dispose();
        active.values().forEach(task -> task.fail(new IllegalStateException("Agent closed")));
        active.clear();
        synchronized (retired) {
            retired.clear();
        }
    }

    private final class Call {
        private final MessageSendParams params;
        private final InboundMessage input;
        private Task original;
        private final boolean isStreaming;
        private final Sinks.Many<StreamingEventKind> response = A2aTaskUpdates.channel();
        private A2aTaskUpdates task;
        private Receipt admission;
        private boolean isStopped;
        private boolean isDisconnected;

        private Call(MessageSendParams params, TrustedSubject subject, boolean isStreaming) {
            this.params = params;
            this.isStreaming = isStreaming;
            String id = params.message().taskId();
            Task previous = id == null ? null : authorize(subject, id, "reply");
            input = A2aTaskMapper.inbound(agent, subject, params, previous);
            if (previous != null) {
                reserve(previous);
            }
        }

        private void reserve(Task current) {
            A2aTaskUpdates existing = active.get(current.id());
            if (existing == null || !existing.session.equals(input.sessionId())) {
                throw new InvalidParamsError();
            }
            existing.reserve(current);
            original = current;
            task = existing;
        }

        private synchronized void beforeAdmission(String goal) {
            if (isStopped || original != null && !original.id().equals(goal)) {
                throw new InvalidParamsError();
            }
            // Classification can resolve an existing task even without a taskId on the wire.
            if (original == null && (active.containsKey(goal) || store.get(goal) != null)) {
                reserve(authorize(input.subject(), goal, "reply"));
            }
        }

        private Flux<StreamingEventKind> start() {
            Disposable.Swap source = Disposables.swap();
            if (!sources.add(source)) {
                release();
                throw new IllegalStateException("Agent closed");
            }
            var binding = new StreamBinding(this::beforeAdmission, this::admitted, A2aAgent.this::project);
            source.update(Flux.defer(() -> engine.stream(input))
                    .contextWrite(context -> context.put(StreamBinding.class, binding))
                    .timeout(Duration.ofMinutes(5))
                    .doOnComplete(this::finish)
                    .doFinally(signal -> sources.remove(source))
                    .subscribe(this::next, this::error));
            return response.asFlux().publishOn(Schedulers.parallel(), 1)
                    .doOnNext(event -> authorize(input.subject(), task.id, "read"))
                    .map(event -> event instanceof Task snapshot && params.configuration() != null
                            ? history(snapshot, params.configuration().historyLength()) : event)
                    .doFinally(signal -> disconnect());
        }

        private synchronized void disconnect() {
            isDisconnected = true;
            if (admission != null) {
                task.leave();
            }
        }

        private void admitted(Receipt receipt) {
            CallbackInvoker.run(() -> begin(receipt),
                    failure -> error(new IllegalStateException("A2A admission result unconfirmed", failure)));
        }

        private synchronized void begin(Receipt receipt) {
            if (isStopped || !input.messageId().equals(receipt.messageId())
                    || receipt.status() != ReceiptStatus.ACCEPTED) {
                throw new IllegalStateException("Invalid A2A admission receipt");
            }
            String goal = receipt.goalId();
            String id = goal == null ? UUID.randomUUID().toString() : goal;
            if (task != null && !task.id.equals(id)) {
                throw new IllegalStateException("Mismatched admission target");
            }
            if (task == null) {
                synchronized (retired) {
                    if (active.containsKey(id) || store.get(id) != null) {
                        throw new IllegalStateException("Task not reserved before admission");
                    }
                    task = new A2aTaskUpdates(id, input.sessionId(), input.subject(), goal, store,
                            A2aAgent.this::retire);
                    active.put(id, task);
                }
            }
            task.begin(params.message(), original, isStreaming ? response : null);
            admission = receipt;
            if (!isDisconnected) {
                task.retain();
            }
            if (!isStreaming && immediate()) {
                respond(task.snapshot());
            }
        }

        private boolean immediate() {
            return params.configuration() != null && Boolean.TRUE.equals(params.configuration().returnImmediately());
        }

        private void next(OutputEvent event) {
            // Goal events arrive via the projection even when the sender disconnects.
            if (isStopped) {
                return;
            }
            if (admission == null) {
                throw new IllegalStateException("A2A requires StreamBinding admission before output");
            }
            if (admission.goalId() == null && input.messageId().equals(event.messageId())) {
                task.accept(event);
            }
        }

        private void finish() {
            if (isStopped) {
                return;
            }
            if (admission == null) {
                throw new IllegalStateException("No admission evidence");
            }
            Task current = task.finish();
            task.release();
            if (isStreaming) {
                response.tryEmitComplete();
                return;
            }
            if (!immediate()) {
                respond(current);
            }
        }

        private void release() {
            if (task != null) {
                task.release();
            }
        }

        private synchronized void error(Throwable failure) {
            if (isStopped) {
                return;
            }
            isStopped = true;
            if (task != null && original == null && admission == null) {
                active.remove(task.id, task);
            }
            try {
                if (admission == null && original != null && failure instanceof EngineRequestException
                        && original.equals(task.snapshot()) && original.status().message() != null) {
                    Message question = Message.builder(original.status().message())
                            .metadata(Map.of("inputStatus", "REJECTED")).build();
                    respond(Task.builder(original).status(new TaskStatus(original.status().state(), question, null))
                            .build());
                } else {
                    log.warn("A2A result unconfirmed: {}", failure.getClass().getSimpleName());
                    response.tryEmitError(failure);
                }
            } finally {
                release();
            }
        }

        private void respond(Task result) {
            A2aTaskUpdates.offer(response, result);
            response.tryEmitComplete();
        }
    }
}
