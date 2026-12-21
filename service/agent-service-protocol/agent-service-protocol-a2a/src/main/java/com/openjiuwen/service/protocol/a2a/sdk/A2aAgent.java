/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.protocol.a2a.storage.GuardedTaskStore;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.NoTaskQueueException;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.UnsupportedOperationError;

import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** A private SDK stack for one configured agent. Never exported as global SDK beans. */
public final class A2aAgent implements AutoCloseable {
    private final String agent;
    private final GuardedTaskStore store;
    private final Queues queues;
    private final EngineAgentExecutor executor;
    private final DefaultRequestHandler handler;
    private final Thread processor;
    private final ExecutorService agents;
    private final ExecutorService consumers;
    private final FineGrainedAuthorizer policy;
    private final boolean directedReplies;

    public A2aAgent(String agent, TaskStore raw, RuntimeEngine engine, FineGrainedAuthorizer policy,
            boolean directedReplies) {
        this.agent = agent;
        this.policy = policy;
        this.directedReplies = directedReplies;
        this.store = new GuardedTaskStore(raw, this::releaseFinal);
        MainEventBus bus = new MainEventBus();
        this.queues = new Queues(store, bus);
        this.executor = new EngineAgentExecutor(agent, engine, store, queues);
        MainEventBusProcessor events = new MainEventBusProcessor(bus, store, (event, task) -> { }, queues);
        events.setPushNotificationExecutor(Runnable::run);
        events.setCallback(store);
        agents = workers("send", 16);
        consumers = workers("events", 32);
        handler = DefaultRequestHandler.create(executor, store, queues, new InMemoryPushNotificationConfigStore(),
                events, agents, consumers);
        processor = new Thread(events, "engine-a2a-" + agent + "-bus");
        processor.setDaemon(true);
        processor.start();
    }

    private ExecutorService workers(String role, int size) {
        AtomicInteger ids = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(size, size, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64), task -> {
                    Thread thread = new Thread(task, "engine-a2a-" + agent + "-" + role + "-" + ids.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public void check(TrustedSubject owner, String action) {
        if (!EntryAccess.allowed(policy, owner, "agent", action, Map.of("agentId", agent))) {
            throw new TaskNotFoundError();
        }
    }

    public Task authorize(TrustedSubject subject, String id, String action) {
        Task task = store.owned(id, subject);
        if (!EntryAccess.allowed(policy, subject, "task", action,
                Map.of("agentId", agent, "taskId", id, "sessionId", task.contextId()))) {
            throw new TaskNotFoundError();
        }
        return task;
    }

    public Task get(TaskQueryParams params, TrustedSubject subject) {
        authorize(subject, params.id(), "read");
        return handler.onGetTask(params, context(subject));
    }

    public EventKind send(MessageSendParams params, TrustedSubject subject) {
        ServerCallContext context = context(subject);
        EventKind result = initialize(params, subject, context, () -> handler.onMessageSend(params, context));
        if (result instanceof Task task) {
            authorize(subject, task.id(), "read");
        }
        return result;
    }

    public Flux<StreamingEventKind> stream(MessageSendParams params, TrustedSubject subject) {
        return Flux.defer(() -> {
            ServerCallContext context = context(subject);
            var publisher = initialize(params, subject, context, () -> handler.onMessageSendStream(params, context));
            return sdkEvents(publisher)
                    .doOnNext(event -> authorize(subject, id(event), "read"))
                    .takeUntil(event -> event instanceof TaskStatusUpdateEvent update && update.isFinalOrInterrupted())
                    .doFinally(signal -> context.invokeEventConsumerCancelCallback());
        });
    }

    private <T> T initialize(MessageSendParams params, TrustedSubject subject, ServerCallContext context,
            Supplier<T> operation) {
        check(subject, "send");
        String id = params.message().taskId();
        Task original = id == null ? null : authorize(subject, id, "reply");
        A2aTaskMapper.validate(params, original, directedReplies);
        if (original == null) {
            return operation.get();
        }
        context.getState().put(EngineAgentExecutor.PREVIOUS, original);
        // The guard is released by the synchronous SDK append. close handles failure before save.
        try (var ignored = store.reserve(original, subject)) {
            return operation.get();
        }
    }

    public Flux<StreamingEventKind> subscribe(TaskIdParams params, TrustedSubject subject) {
        return Flux.defer(() -> {
            String id = params.id();
            authorize(subject, id, "subscribe");
            // SDK 1.0 reads its initial Task before tapping. Re-read after the tap and never
            // deliver older queued deltas after a newer snapshot.
            var child = queues.capture();
            try {
                var publisher = handler.onSubscribeToTask(params, context(subject));
                Task current = authorize(subject, id, "subscribe");
                return sdkEvents(publisher).switchOnFirst((first, events) -> {
                    if (!(first.get() instanceof Task initial) || initial.equals(current)) {
                        return events;
                    }
                    Flux<StreamingEventKind> latest = Flux.just(current);
                    return current.status().state().isFinal() ? latest : latest.concatWith(Flux.error(
                            new UnsupportedOperationError(null, "Task changed while subscribing. Read GetTask", null)));
                }).doOnNext(event -> authorize(subject, id, "subscribe"))
                        .takeUntil(event -> event instanceof TaskStatusUpdateEvent update && update.isFinal())
                        .doFinally(signal -> {
                            child.close();
                            if (store.isTaskFinalized(id)) {
                                releaseFinal(id);
                            }
                        });
            } catch (RuntimeException error) {
                child.close();
                throw error;
            } finally {
                queues.endCapture();
            }
        });
    }

    private static Flux<StreamingEventKind> sdkEvents(Flow.Publisher<StreamingEventKind> publisher) {
        // SDK 1.0 can release a burst when a single request races an event. Drain it here
        // before the one-frame HTTP writer, with a separate bounded backlog per connection.
        return JdkFlowAdapter.flowPublisherToFlux(publisher).onBackpressureBuffer(256);
    }

    private static String id(StreamingEventKind event) {
        if (event instanceof Task task) {
            return task.id();
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return status.taskId();
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskArtifactUpdateEvent artifact) {
            return artifact.taskId();
        }
        throw new TaskNotFoundError();
    }

    private static ServerCallContext context(TrustedSubject subject) {
        return new ServerCallContext(new Caller(subject.userId()), Map.of(EntryAccess.SUBJECT, subject), Set.of());
    }

    private record Caller(String name) implements User {
        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return name;
        }
    }

    private void releaseFinal(String id) {
        if (queues.getActiveChildQueueCount(id) == 0) {
            try {
                queues.close(id);
            } catch (NoTaskQueueException alreadyClosed) {
                // Last client and processor can both observe the terminal snapshot.
            }
        }
    }

    @Override
    public void close() {
        executor.close();
        agents.shutdownNow();
        consumers.shutdownNow();
        processor.interrupt();
        try {
            processor.join(3000);
            agents.awaitTermination(3, TimeUnit.SECONDS);
            consumers.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** SubscribeToTask in SDK 1.0 has no consumer cancel hook. Close only its own tapped queue. */
    private static final class Queues extends InMemoryQueueManager {
        private final ThreadLocal<Child> capture = new ThreadLocal<>();

        Queues(GuardedTaskStore store, MainEventBus bus) {
            super(store, bus);
        }

        Child capture() {
            Child child = new Child();
            capture.set(child);
            return child;
        }

        void endCapture() {
            capture.remove();
        }

        @Override
        public EventQueue tap(String id) {
            return remember(super.tap(id));
        }

        @Override
        public EventQueue createOrTap(String id) {
            return remember(super.createOrTap(id));
        }

        private EventQueue remember(EventQueue queue) {
            Child child = capture.get();
            if (child != null) {
                child.queue = queue;
            }
            return queue;
        }

        private static final class Child {
            private EventQueue queue;

            void close() {
                if (queue != null) {
                    queue.close(true);
                }
            }
        }
    }
}
