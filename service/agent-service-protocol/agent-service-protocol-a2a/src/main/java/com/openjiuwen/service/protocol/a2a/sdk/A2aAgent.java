/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.StreamBinding;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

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

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** One protocol store per agent. Engine executions are independent of HTTP clients. */
public final class A2aAgent implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(A2aAgent.class);
    private static final int RETIRED_TASK_LIMIT = 128;

    private final String agent;
    private final TaskStore store;
    private final RuntimeEngine engine;
    private final FineGrainedAuthorizer policy;
    private final Map<String, A2aTaskUpdates> active = new ConcurrentHashMap<>();
    private final Map<String, TrustedSubject> retired = new LinkedHashMap<>();
    private final Disposable.Composite sources = Disposables.composite();

    public A2aAgent(String agent, TaskStore store, RuntimeEngine engine, FineGrainedAuthorizer policy) {
        this.agent = agent;
        this.store = store;
        this.engine = engine;
        this.policy = policy;
    }

    public void check(TrustedSubject owner, String action) {
        if (!EntryAccess.allowed(policy, owner, "agent", action, Map.of("agentId", agent))) {
            throw new TaskNotFoundError();
        }
    }

    public Task authorize(TrustedSubject subject, String id, String action) {
        A2aTaskUpdates task;
        Task snapshot = null;
        synchronized (retired) {
            task = active.get(id);
            if (!subject.equals(task == null ? retired.get(id) : task.owner)) {
                throw new TaskNotFoundError();
            }
            if (task == null) {
                snapshot = store.get(id);
            }
        }
        if (task != null) {
            snapshot = task.snapshot();
        }
        if (snapshot == null || !EntryAccess.allowed(policy, subject, "task", action,
                Map.of("agentId", agent, "taskId", id, "sessionId", snapshot.contextId()))) {
            throw new TaskNotFoundError();
        }
        return snapshot;
    }

    private void retire(A2aTaskUpdates task) {
        synchronized (retired) {
            if (active.remove(task.id, task)) {
                retired.put(task.id, task.owner);
            }
            while (retired.size() > RETIRED_TASK_LIMIT) {
                String oldest = retired.keySet().iterator().next();
                store.delete(oldest);
                retired.remove(oldest);
            }
        }
    }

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

    public Mono<Task> send(MessageSendParams params, TrustedSubject subject) {
        return invoke(params, subject, false).cast(Task.class).single();
    }

    public Flux<StreamingEventKind> stream(MessageSendParams params, TrustedSubject subject) {
        return invoke(params, subject, true);
    }

    private Flux<StreamingEventKind> invoke(MessageSendParams params, TrustedSubject subject, boolean streaming) {
        return Flux.defer(() -> {
            check(subject, "send");
            String id = params.message().taskId();
            Task original = id == null ? null : authorize(subject, id, "reply");
            InboundMessage input = A2aTaskMapper.inbound(agent, subject, params, original);
            return new Call(params, input, original, streaming).start();
        });
    }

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

    /** The same bound goal may progress through a different entry while every HTTP client is offline. */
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
        private final Task original;
        private final boolean streaming;
        private final Sinks.Many<StreamingEventKind> response = A2aTaskUpdates.channel();
        private A2aTaskUpdates task;
        private Receipt admission;
        private boolean stopped;
        private boolean claimed;
        private boolean disconnected;

        private Call(MessageSendParams params, InboundMessage input, Task original, boolean streaming) {
            this.params = params;
            this.input = input;
            this.original = original;
            this.streaming = streaming;
        }

        private Flux<StreamingEventKind> start() {
            if (original != null) {
                task = active.get(original.id());
                if (task == null) {
                    throw new InvalidParamsError();
                }
                task.reserve(original);
                claimed = true;
            }
            Disposable.Swap source = Disposables.swap();
            if (!sources.add(source)) {
                release();
                throw new IllegalStateException("Agent closed");
            }
            var binding = new StreamBinding(this::admitted, A2aAgent.this::project);
            source.update(Flux.defer(() -> engine.stream(input))
                    .contextWrite(context -> context.put(StreamBinding.class, binding))
                    .timeout(Duration.ofMinutes(5))
                    .doFinally(signal -> sources.remove(source))
                    .subscribe(this::next, this::error, this::finish));
            return response.asFlux().publishOn(Schedulers.parallel(), 1)
                    .doOnNext(event -> authorize(input.subject(), task.id, "read"))
                    .map(event -> event instanceof Task snapshot && params.configuration() != null
                            ? history(snapshot, params.configuration().historyLength()) : event)
                    .doFinally(signal -> disconnect());
        }

        private synchronized void disconnect() {
            disconnected = true;
            if (admission != null) {
                task.leave();
            }
        }

        private void admitted(Receipt receipt) {
            try {
                begin(receipt);
            } catch (RuntimeException failure) {
                error(failure);
            }
        }

        private synchronized void begin(Receipt receipt) {
            if (!input.messageId().equals(receipt.messageId()) || receipt.status() != ReceiptStatus.ACCEPTED) {
                throw new IllegalStateException("Invalid A2A admission receipt");
            }
            String goal = receipt.goalId();
            String id = goal == null ? UUID.randomUUID().toString() : goal;
            if (task != null && !task.id.equals(id)) {
                throw new InvalidParamsError();
            }
            if (task == null) {
                synchronized (retired) {
                    task = active.get(id);
                    if (task == null) {
                        if (store.get(id) != null) {
                            throw new InvalidParamsError("Task unavailable");
                        }
                        task = new A2aTaskUpdates(id, input.sessionId(), input.subject(), goal, store, A2aAgent.this::retire);
                        active.put(id, task);
                        claimed = true;
                    }
                }
                if (!claimed) {
                    Task current = authorize(input.subject(), id, "reply");
                    if (!task.session.equals(input.sessionId())) {
                        throw new TaskNotFoundError();
                    }
                    task.reserve(current);
                    claimed = true;
                }
            }
            try {
                task.begin(params.message(), original, streaming ? response : null);
            } catch (RuntimeException failure) {
                if (!task.initialized()) {
                    active.remove(task.id, task);
                }
                throw failure;
            }
            admission = receipt;
            if (!disconnected) {
                task.retain();
            }
            if (!streaming && immediate()) {
                respond(task.snapshot());
            }
        }

        private boolean immediate() {
            return params.configuration() != null && Boolean.TRUE.equals(params.configuration().returnImmediately());
        }

        private void next(OutputEvent event) {
            // Goal events arrive via the projection even when the sender disconnects.
            if (stopped) {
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
            if (stopped) {
                return;
            }
            try {
                if (admission == null) {
                    throw new IllegalStateException("No admission evidence");
                }
                Task current = task.finish();
                release();
                if (streaming) {
                    response.tryEmitComplete();
                } else if (!immediate()) {
                    respond(current);
                }
            } catch (RuntimeException failure) {
                error(failure);
            }
        }

        private void release() {
            if (claimed) {
                claimed = false;
                task.release();
            }
        }

        private void error(Throwable failure) {
            stopped = true;
            try {
                if (admission == null && original != null && failure instanceof EngineRequestException
                        && original.equals(task.snapshot()) && original.status().message() != null) {
                    Message question = Message.builder(original.status().message())
                            .metadata(Map.of("inputStatus", "REJECTED")).build();
                    respond(Task.builder(original).status(new TaskStatus(original.status().state(), question, null)).build());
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
