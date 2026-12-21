/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.protocol.a2a.storage.GuardedTaskStore;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalWaitReason;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class A2aProtocolIntegrationTest {
    private static final TrustedSubject USER = new TrustedSubject("tenant", "user", "space", "p1");
    private final Script engine = new Script();
    private final InMemoryTaskStore raw = new InMemoryTaskStore();
    private final A2aAgent agent = new A2aAgent("travel", raw, engine, null, true);

    @AfterEach
    void close() {
        agent.close();
    }

    @Test
    void oneTaskOneStoreAndNoRejectedReplyConsumesAQuestion() {
        Task waiting = (Task) agent.send(input(null, "M1", null), USER);
        assertThat(waiting.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(A2aTaskMapper.binding(waiting)).isEqualTo(new Target("G1", null, "I7", "O1"));
        assertThat(raw.get(waiting.id())).isEqualTo(waiting);
        assertThat(engine.inputs.get(0).target()).isEqualTo(Target.none());
        String id = waiting.id();
        assertThatThrownBy(() -> agent.send(input(id, "M2", "I6"), USER)).isInstanceOf(InvalidParamsError.class);
        assertThatThrownBy(() -> agent.get(new TaskQueryParams(id),
                new TrustedSubject("tenant", "user", "space", "other"))).isInstanceOf(TaskNotFoundError.class);
        assertThat(raw.get(id)).isEqualTo(waiting);
        engine.events = msg -> Flux.error(new EngineRequestException(RuntimeError.of(RuntimeErrorCode.OVERLOADED, "busy")));
        Task rejected = (Task) agent.send(input(id, "M3", "I7"), USER);
        assertThat(rejected.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(rejected.status().message().parts()).isEqualTo(waiting.status().message().parts());
        assertThat(rejected.status().message().metadata()).containsEntry("inputStatus", "REJECTED");
        assertThat(A2aTaskMapper.binding(rejected)).isEqualTo(A2aTaskMapper.binding(waiting));
        engine.events = msg -> Flux.just(event(msg, 20, EventType.RESULT, "booked"));
        Task done = (Task) agent.send(input(id, "M4", "I7"), USER);
        assertThat(engine.inputs).hasSize(3);
        assertThat(engine.inputs.get(2).target()).isEqualTo(A2aTaskMapper.binding(waiting));
        assertThat(engine.inputs.get(2).metadata()).containsEntry("purpose", "reply");
        assertThat(done.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(done.artifacts()).hasSize(1);
        assertThat(A2aTaskMapper.binding(done)).isEqualTo(Target.goal("G1"));
        assertThat(agent.get(new TaskQueryParams(id), USER)).isEqualTo(done);
        assertThatThrownBy(() -> agent.send(input(id, "M5", "I7"), USER)).isInstanceOf(InvalidParamsError.class);
        assertThat(raw.get(id)).isEqualTo(done);
    }

    @Test
    void rejectionAfterAppendCannotReviveAReplacedQuestion() {
        var guard = new GuardedTaskStore(new InMemoryTaskStore(), ignored -> { });
        guard.claim("T", USER);
        Consumer<Event> persist = event -> {
            try {
                new TaskManager("T", "C1", guard, null).process(event, false);
                guard.onEventProcessed("T", event);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        };
        TaskState waiting = TaskState.TASK_STATE_INPUT_REQUIRED;
        var first = A2aTaskMapper.status("T", "C1", waiting, new Target("G1", null, "I7", null), "old");
        guard.deliver("T", first, task -> task == null, persist);
        guard.finishSend("T");
        Task previous = guard.get("T");
        Message reply = input("T", "M2", "I7").message();
        try (var ignored = guard.reserve(previous, USER)) {
            Task appended = new TaskManager("T", "C1", guard, reply).updateWithMessage(reply, previous);
            var update = A2aTaskMapper.status("T", "C1", waiting, new Target("G1", null, "I8", null), "new");
            guard.deliver("T", update, appended::equals, persist);
            Task latest = guard.get("T");
            var delivery = new A2aTaskUpdates(engine, guard, null).new Delivery("T",
                    A2aTaskMapper.inbound("travel", "C1", USER, reply, appended));
            assertThatThrownBy(() -> delivery.rejected(previous, appended, persist))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(guard.get("T")).isEqualTo(latest);
            assertThat(A2aTaskMapper.binding(latest).interactionId()).isEqualTo("I8");
        } finally {
            guard.finishSend("T");
        }
    }

    @Test
    void streamingInterruptReleasesOnlyThisCallAndDoesNotCloseTask() {
        var events = agent.stream(input(null, "M1", null), USER).collectList().block(Duration.ofSeconds(8));
        assertThat(events.get(0)).isInstanceOf(Task.class);
        TaskStatusUpdateEvent last = (TaskStatusUpdateEvent) events.get(events.size() - 1);
        assertThat(last.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        Task snapshot = raw.get(last.taskId());
        assertThat(agent.subscribe(new TaskIdParams(last.taskId()), USER).next().block(Duration.ofSeconds(3)))
                .isEqualTo(snapshot);
        assertThat(snapshot.metadata()).isEqualTo(last.metadata());
        assertThat(engine.inputs).hasSize(1);
        assertThat(engine.observations).isEmpty();
    }

    @Test
    void afterAllClientsDisconnectOnlyMatchingFeedbackAdvancesTheTask() {
        Sinks.Many<OutputEvent> source = Sinks.many().unicast().onBackpressureBuffer();
        engine.background = source.asFlux();
        engine.events = input -> Flux.just(event(input, 10, EventType.GOAL_STATE, new GoalStateChange("G1",
                GoalStateChange.Kind.WAITING, null, GoalWaitReason.EXTERNAL_RESULT, null, null, null, null)));
        Task waiting = (Task) agent.send(input(null, "M1", null), USER);
        assertThat(waiting.status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
        assertThatThrownBy(() -> agent.send(input(waiting.id(), "M2", null), USER))
                .isInstanceOf(UnsupportedOperationError.class);
        assertThat(raw.get(waiting.id())).isEqualTo(waiting);
        assertThat(engine.observations).containsExactly(new SubscriptionRequest("travel", "G1", null, 10L, USER));
        source.tryEmitNext(new OutputEvent("G1", "R1", "M1", 10, EventType.RESULT, "duplicate"));
        source.tryEmitNext(new OutputEvent("G1", "R2", "other", 11, EventType.RESULT, "other message"));
        source.tryEmitNext(new OutputEvent("G1", "R3", "M1", 12, EventType.RESULT, "confirmed"));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
            Task updated = agent.get(new TaskQueryParams(waiting.id()), USER);
            assertThat(updated.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(updated.artifacts()).singleElement().satisfies(artifact ->
                    assertThat(artifact.parts()).containsExactly(new TextPart("confirmed")));
            assertThat(source.currentSubscriberCount()).isZero();
        });
        assertThat(engine.inputs).hasSize(1);
    }

    @Test
    void rereadsTerminalSnapshotWhenCompletionRacesTheSdkTap() {
        // The first read checks ownership. The second returns an intentionally stale SDK snapshot.
        class CompletingStore extends InMemoryTaskStore {
            private final Thread caller = Thread.currentThread();
            private int reads = -1;

            @Override
            public Task get(String id) {
                Task before = super.get(id);
                if (Thread.currentThread() == caller && reads >= 0 && ++reads == 2) {
                    save(Task.builder(before).status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build(), false);
                }
                return before;
            }
        }
        CompletingStore store = new CompletingStore();
        try (A2aAgent isolated = new A2aAgent("late", store, engine, null, true)) {
            Task waiting = (Task) isolated.send(input(null, "M1", null), USER);
            store.reads = 0;
            var received = isolated.subscribe(new TaskIdParams(waiting.id()), USER)
                    .collectList().block(Duration.ofSeconds(4));
            assertThat(received).containsExactly(store.get(waiting.id()));
            assertThat(store.get(waiting.id()).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(engine.inputs).hasSize(1);
        }
    }

    @Test
    void leavingTheStreamingResponseDoesNotCancelExecutionOrLoseTheFinalArtifact() {
        Sinks.One<OutputEvent> result = Sinks.one();
        engine.events = message -> Flux.concat(Flux.just(event(message, 1, EventType.PROGRESS, "booking")),
                result.asMono());
        Task created = (Task) agent.stream(input(null, "M1", null), USER).next().block(Duration.ofSeconds(4));
        result.tryEmitValue(new OutputEvent("G1", "R1", "M1", 2, EventType.RESULT, "confirmed"));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            Task current = agent.get(new TaskQueryParams(created.id()), USER);
            assertThat(current.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(current.artifacts()).singleElement().satisfies(artifact ->
                    assertThat(artifact.parts()).containsExactly(new TextPart("confirmed")));
        });
        assertThat(engine.inputs).hasSize(1);
        assertThat(engine.observations).isEmpty();
    }

    @Test
    void oneSubscriberCanLeaveWhileAnotherKeepsObserving() throws Exception {
        Task waiting = (Task) agent.send(input(null, "M1", null), USER);
        TaskIdParams task = new TaskIdParams(waiting.id());
        CountDownLatch snapshotRead = new CountDownLatch(1);
        var subscribed = agent.subscribe(task, USER).doOnNext(event -> snapshotRead.countDown())
                .collectList().toFuture();
        assertThat(snapshotRead.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(agent.subscribe(task, USER).next().block(Duration.ofSeconds(3))).isEqualTo(waiting);
        engine.events = msg -> Flux.just(event(msg, 15, EventType.RESULT, "booking"));
        agent.send(input(waiting.id(), "M2", "I7"), USER);
        var observed = subscribed.get(4, TimeUnit.SECONDS);
        assertThat(observed.get(0)).isEqualTo(waiting);
        assertThat(((TaskStatusUpdateEvent) observed.get(observed.size() - 1)).status().state())
                .isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(engine.inputs).hasSize(2);
        assertThat(engine.observations).isEmpty();
    }

    @Test
    void streamingReplyAndSubscriptionSurviveBurstWithSingleFrameDemand() throws Exception {
        Task waiting = (Task) agent.send(input(null, "M1", null), USER);
        CountDownLatch attached = new CountDownLatch(1);
        var subscription = agent.subscribe(new TaskIdParams(waiting.id()), USER)
                .publishOn(Schedulers.parallel(), 1)
                .doOnNext(event -> attached.countDown())
                .collectList().toFuture();
        assertThat(attached.await(3, TimeUnit.SECONDS)).isTrue();
        engine.events = message -> Flux.range(1, 48)
                .map(i -> event(message, i, EventType.ARTIFACT, Integer.toString(i)))
                .concatWithValues(event(message, 49, EventType.RESULT, ""));
        var reply = agent.stream(input(waiting.id(), "M2", "I7"), USER)
                .publishOn(Schedulers.parallel(), 1)
                .collectList().block(Duration.ofSeconds(6));
        List<StreamingEventKind> observed = subscription.get(6, TimeUnit.SECONDS);
        assertThat(observed.get(0)).isEqualTo(waiting);
        assertThat(observed.subList(1, observed.size())).containsExactlyElementsOf(reply);
        assertThat(reply).filteredOn(TaskArtifactUpdateEvent.class::isInstance).hasSize(48);
        assertThat(reply.get(reply.size() - 1)).isInstanceOfSatisfying(TaskStatusUpdateEvent.class,
                update -> assertThat(update.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED));
        assertThat(engine.inputs).hasSize(2);
    }

    @Test
    void stalledSubscriptionOverflowsOnlyItsOwnBacklog() {
        Task waiting = (Task) agent.send(input(null, "M1", null), USER);
        engine.events = message -> Flux.range(1, 300)
                .map(i -> event(message, i, EventType.PROGRESS, "progress-" + i))
                .concatWithValues(event(message, 301, EventType.RESULT, "finished"));
        StepVerifier.create(agent.subscribe(new TaskIdParams(waiting.id()), USER), 1)
                .expectNext(waiting)
                .then(() -> {
                    Task done = (Task) agent.send(input(waiting.id(), "M2", "I7"), USER);
                    assertThat(done.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
                })
                .thenRequest(Long.MAX_VALUE)
                .thenConsumeWhile(event -> event instanceof TaskStatusUpdateEvent update && !update.isFinal())
                .expectErrorMatches(Exceptions::isOverflow)
                .verify(Duration.ofSeconds(8));
        assertThat(raw.get(waiting.id()).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(engine.inputs).hasSize(2);
    }

    static MessageSendParams input(String task, String id, String question) {
        var message = Message.builder().messageId(id).role(Message.Role.ROLE_USER).contextId("C1")
                .parts(new TextPart("book")).taskId(task);
        if (question != null) {
            message.metadata(Map.of("interactionId", question, "purpose", "reply"));
        }
        return new MessageSendParams(message.build(), null, null);
    }

    static OutputEvent event(InboundMessage input, int sequence, EventType type, Object payload) {
        return new OutputEvent("G1", "R1", input.messageId(), sequence, type, payload);
    }

    static final class Script implements RuntimeEngine {
        final List<InboundMessage> inputs = new CopyOnWriteArrayList<>();
        final List<SubscriptionRequest> observations = new CopyOnWriteArrayList<>();
        Function<InboundMessage, Flux<OutputEvent>> events = input -> Flux.just(
                event(input, 1, EventType.PROGRESS, "checking"),
                event(input, 2, EventType.INTERACTION_REQUIRED, Map.of("message", "Confirm?", "interactionId", "I7",
                        "operationId", "O1", "secret", "private")));
        Flux<OutputEvent> background = Flux.empty();

        @Override
        public Mono<Receipt> submit(InboundMessage message) {
            throw new AssertionError("unexpected submit");
        }

        @Override
        public Flux<OutputEvent> stream(InboundMessage message) {
            inputs.add(message);
            return events.apply(message);
        }

        @Override
        public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
            observations.add(request);
            return background;
        }

        @Override
        public Mono<Receipt> control(ControlCommand command) {
            throw new AssertionError("unexpected control");
        }
    }
}
