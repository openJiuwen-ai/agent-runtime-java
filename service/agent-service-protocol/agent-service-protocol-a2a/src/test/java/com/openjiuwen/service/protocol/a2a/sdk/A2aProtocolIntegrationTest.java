/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.StreamBinding;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.security.AuthorizationResult;

import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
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
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Verifies task lifecycle and delivery through the A2A adapter.
 *
 * @since 0.1.6
 */
class A2aProtocolIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final TrustedSubject USER = new TrustedSubject("tenant", "user", "space", "p1");

    private final Script engine = new Script();
    private final InMemoryTaskStore raw = new InMemoryTaskStore();
    private final AtomicBoolean canObserve = new AtomicBoolean(true);
    private final A2aAgent agent = new A2aAgent("travel", raw, engine,
            request -> canObserve.get() || !"subscribe".equals(request.action())
                    ? AuthorizationResult.allow() : AuthorizationResult.deny("revoked"), null);

    @AfterEach
    void close() {
        agent.close();
    }

    @Test
    void rejectedReplyLeavesThePublicQuestionAndSnapshotIntact() {
        var stream = agent.stream(input(null, "M1"), USER).collectList().block(TIMEOUT);
        TaskStatusUpdateEvent question = assertInstanceOf(TaskStatusUpdateEvent.class, stream.get(stream.size() - 1));
        Task waiting = get(question.taskId());
        assertThat(question.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(waiting.metadata()).isEqualTo(question.metadata());
        assertThat(A2aTaskMapper.binding(waiting)).isEqualTo(new Target("G1", null, "I7", "O1"));
        String id = waiting.id();
        Message reply = Message.builder(input(id, "M2").message())
                .metadata(Map.of("purpose", "reply", "interactionId", "I7")).build();
        assertThatThrownBy(() -> agent.send(new MessageSendParams(reply, null, null), USER).block(TIMEOUT))
                .isInstanceOf(UnsupportedOperationError.class);
        assertThatThrownBy(() -> agent.get(new TaskQueryParams(id),
                new TrustedSubject("tenant", "user", "space", "other"))).isInstanceOf(TaskNotFoundError.class);
        assertThat(get(id)).isEqualTo(waiting);
        var busy = new EngineRequestException(RuntimeError.of(RuntimeErrorCode.OVERLOADED, "busy"));
        engine.events = msg -> {
            throw busy;
        };
        Task rejected = send(id, "M3");
        assertThat(rejected.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(rejected.status().message().parts()).isEqualTo(waiting.status().message().parts());
        assertThat(rejected.status().message().metadata()).containsEntry("inputStatus", "REJECTED");
        assertThat(A2aTaskMapper.binding(rejected)).isEqualTo(A2aTaskMapper.binding(waiting));
        assertThat(get(id)).isEqualTo(waiting);

        // Cancellation arrives while the next reply is being admitted. A rejection cannot restore the question.
        engine.events = msg -> {
            engine.projection.accept(cancelled(engine.inputs.get(0), 3));
            throw busy;
        };
        assertThatThrownBy(() -> send(id, "M4")).isSameAs(busy);
        assertThat(get(id).status().state()).isEqualTo(TaskState.TASK_STATE_CANCELED);
        assertThat(engine.inputs).extracting(InboundMessage::messageId).containsExactly("M1", "M3", "M4");
    }

    @Test
    void retentionEvictsTheOldestCompletedTaskButKeepsPendingQuestions() {
        engine.events = msg -> Flux.just(event(msg, 1, EventType.INTERACTION_REQUIRED, "Confirm?"));
        Task waiting = send(null, "question");
        assertThat(waiting.status().message().parts()).containsExactly(new TextPart("Confirm?"));
        assertThat(A2aTaskMapper.binding(waiting)).isEqualTo(Target.goal("G1"));
        engine.isStandalone = true;
        engine.events = msg -> Flux.just(new OutputEvent(null, msg.messageId(), msg.messageId(),
                1, EventType.RESULT, "done"));
        Task first = send(null, "run0");
        var read = new TaskQueryParams(first.id());
        assertThatThrownBy(() -> agent.get(read, new TrustedSubject("tenant", "other", "space", "p1")))
                .isInstanceOf(TaskNotFoundError.class);
        assertThatThrownBy(() -> agent.subscribe(new TaskIdParams(first.id()), USER).blockFirst(TIMEOUT))
                .isInstanceOf(UnsupportedOperationError.class);
        for (int i = 1; i < 128; i++) {
            send(null, "run" + i);
        }
        assertThat(agent.get(read, USER)).isEqualTo(first);
        Task last = send(null, "run128");
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(raw.get(first.id())).isNull());
        assertThatThrownBy(() -> agent.get(read, USER)).isInstanceOf(TaskNotFoundError.class);
        assertThat(get(last.id())).isEqualTo(last);
        assertThat(get(waiting.id())).isEqualTo(waiting);
    }

    @Test
    void streamDisconnectKeepsExecutionAndFinalArtifact() {
        Sinks.One<OutputEvent> result = Sinks.one();
        engine.events = message -> Flux.concat(Flux.just(event(message, 1, EventType.PROGRESS, "booking")),
                result.asMono(), Flux.just(closed(message, 3)));
        Task created = assertInstanceOf(Task.class, agent.stream(input(null, "M1"), USER).next().block(TIMEOUT));
        result.tryEmitValue(new OutputEvent("G1", "R1", "M1", 2, EventType.RESULT, "confirmed"));
        await().atMost(TIMEOUT).untilAsserted(() -> {
            Task current = get(created.id());
            assertThat(current.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(current.artifacts()).singleElement().satisfies(artifact ->
                    assertThat(artifact.parts()).containsExactly(new TextPart("confirmed")));
        });
        assertThat(engine.inputs).hasSize(1);
    }

    @Test
    void revokingObservationStopsDeliveryWithoutStoppingTheTask() {
        Task waiting = send(null, "M1");
        StepVerifier.create(agent.subscribe(new TaskIdParams(waiting.id()), USER))
                .expectNext(waiting)
                .then(() -> {
                    canObserve.set(false);
                    engine.events = msg -> Flux.just(event(msg, 3, EventType.RESULT, "confirmed"), closed(msg, 4));
                    send(waiting.id(), "M2");
                })
                .expectError(TaskNotFoundError.class).verify(TIMEOUT);
        assertThat(get(waiting.id()).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(engine.inputs).hasSize(2);
    }

    @Test
    void lateSubscriberSeesSnapshotBeforeBurst() {
        Task waiting = send(null, "M1");
        TaskIdParams task = new TaskIdParams(waiting.id());
        engine.events = message -> Flux.range(3, 48)
                .map(i -> event(message, i, EventType.ARTIFACT, Integer.toString(i)))
                .concatWithValues(event(message, 51, EventType.RESULT, ""), closed(message, 52));
        List<StreamingEventKind> reply = new ArrayList<>();
        StepVerifier.create(agent.subscribe(task, USER), 0)
                .then(() -> assertThat(agent.subscribe(task, USER).next().block(TIMEOUT)).isEqualTo(waiting))
                .then(() -> agent.stream(input(waiting.id(), "M2"), USER)
                        .publishOn(Schedulers.parallel(), 1).doOnNext(reply::add).blockLast(TIMEOUT))
                .thenRequest(1).expectNext(waiting)
                .thenRequest(Long.MAX_VALUE).recordWith(ArrayList::new)
                .thenConsumeWhile(event -> true)
                .consumeRecordedWith(events -> assertThat(events).containsExactlyElementsOf(reply))
                .expectComplete().verify(TIMEOUT);
        assertThat(reply.get(0)).isInstanceOfSatisfying(TaskStatusUpdateEvent.class,
                update -> assertThat(update.isFinal()).isFalse());
        assertThat(reply).filteredOn(TaskArtifactUpdateEvent.class::isInstance).hasSize(48);
        assertThat(reply.get(reply.size() - 1)).isInstanceOfSatisfying(TaskStatusUpdateEvent.class,
                update -> assertThat(update.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED));
        assertThat(engine.inputs).hasSize(2);
    }

    @Test
    void stalledSubscriptionOverflowsOnlyItsOwnBacklog() {
        Task waiting = send(null, "M1");
        engine.events = message -> Flux.range(3, 300)
                .map(i -> event(message, i, EventType.PROGRESS, "progress-" + i))
                .concatWithValues(event(message, 303, EventType.RESULT, "finished"), closed(message, 304));
        StepVerifier.create(agent.subscribe(new TaskIdParams(waiting.id()), USER), 1)
                .expectNext(waiting)
                .then(() -> {
                    Task done = send(waiting.id(), "M2");
                    assertThat(done.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
                })
                .thenRequest(Long.MAX_VALUE)
                .thenConsumeWhile(event -> event instanceof TaskStatusUpdateEvent update && !update.isFinal())
                .expectErrorMatches(Exceptions::isOverflow)
                .verify(Duration.ofSeconds(8));
        assertThat(get(waiting.id()).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(engine.inputs).hasSize(2);
    }

    @Test
    void onlyOneContinuationIsAdmittedAndTheNewQuestionSurvives() {
        Task waiting = send(null, "M1");
        Sinks.One<OutputEvent> answer = Sinks.one();
        engine.events = message -> answer.asMono().flux();
        var pending = agent.send(input(waiting.id(), "M2"), USER).toFuture();
        assertThat(get(waiting.id()).status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
        assertThatThrownBy(() -> send(waiting.id(), "M3"))
                .isInstanceOf(InvalidParamsError.class);
        answer.tryEmitValue(new OutputEvent("G1", "R2", "M2", 3, EventType.INTERACTION_REQUIRED,
                Map.of("question", "Change date?", "interactionId", "I8")));
        Task current = pending.orTimeout(3, TimeUnit.SECONDS).join();
        assertThat(A2aTaskMapper.binding(current).interactionId()).isEqualTo("I8");
        assertThat(get(waiting.id())).isEqualTo(current);
        assertThat(engine.inputs).hasSize(2);
        assertThat(current.history()).filteredOn(message -> message.role() == Message.Role.ROLE_USER)
                .extracting(Message::messageId).containsExactly("M1", "M2");
    }

    @Test
    void anInterruptedOutputStreamCannotPublishThePendingCloseAsSuccess() {
        engine.events = msg -> Flux.just(event(msg, 1, EventType.RUN_STATE, RunState.RUNNING), closed(msg, 2));
        assertThatThrownBy(() -> send(null, "M1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(raw.get("G1").status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
        assertThatThrownBy(() -> get("G1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unconfirmed");
        assertThatThrownBy(() -> agent.subscribe(new TaskIdParams("G1"), USER).blockFirst(TIMEOUT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unconfirmed");
    }

    @Test
    void stoppingOneRunDoesNotCancelAnOpenGoal() {
        engine.events = msg -> Flux.just(event(msg, 1, EventType.RUN_STATE, RunState.RUNNING),
                event(msg, 2, EventType.RUN_STATE, RunState.CANCELLED));
        Task open = send(null, "M1");
        assertThat(open.status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
        engine.events = msg -> Flux.just(cancelled(msg, 3));
        Task canceled = send(open.id(), "M2");
        assertThat(canceled.status().state()).isEqualTo(TaskState.TASK_STATE_CANCELED);
    }

    @Test
    void rejectionOfAnUnrelatedSupplementCannotFailAPendingOperation() {
        var waiting = new GoalStateChange("G1", GoalStateChange.Kind.WAITING, null,
                GoalWaitReason.EXTERNAL_RESULT, null, null, null, null);
        engine.events = input -> Flux.just(event(input, 1, EventType.GOAL_STATE, waiting)).concatWith(Flux.defer(() -> {
            Task pending = get("G1");
            engine.projection.accept(new OutputEvent("G1", "R1", "M2", 2, EventType.ERROR,
                    RuntimeError.of(RuntimeErrorCode.INVALID_INPUT, "rejected")));
            assertThat(get("G1")).isEqualTo(pending);
            engine.projection.accept(new OutputEvent("G1", "R1", "M2", 3, EventType.MESSAGE,
                    Map.of("event", "message", "content", "other input")));
            return Flux.just(new OutputEvent("G1", "R2", "M1", 4, EventType.RESULT, "confirmed"));
        }));
        var reply = agent.stream(input(null, "M1"), USER).ofType(TaskArtifactUpdateEvent.class);
        assertThat(reply.collectList().block(TIMEOUT)).extracting(update -> update.artifact().parts())
                .containsExactly(List.of(new TextPart("confirmed")));
        assertThat(get("G1").artifacts()).hasSize(2);
    }

    private Task send(String task, String message) {
        return agent.send(input(task, message), USER).block(TIMEOUT);
    }

    private Task get(String id) {
        return agent.get(new TaskQueryParams(id), USER);
    }

    static MessageSendParams input(String task, String id) {
        return new MessageSendParams(Message.builder().messageId(id).role(Message.Role.ROLE_USER).contextId("C1")
                .parts(new TextPart("book")).taskId(task).build(), null, null);
    }

    private static OutputEvent cancelled(InboundMessage input, int sequence) {
        return event(input, sequence, EventType.GOAL_STATE, new GoalStateChange("G1",
                GoalStateChange.Kind.CLOSED, null, null, null, null, GoalCloseReason.CANCELLED, null));
    }

    static OutputEvent closed(InboundMessage input, int sequence) {
        return event(input, sequence, EventType.GOAL_STATE, new GoalStateChange("G1", GoalStateChange.Kind.CLOSED,
                null, null, null, null, GoalCloseReason.COMPLETED, null));
    }

    static OutputEvent event(InboundMessage input, int sequence, EventType type, Object payload) {
        return new OutputEvent("G1", "R1", input.messageId(), sequence, type, payload);
    }

    static final class Script implements RuntimeEngine {
        final List<InboundMessage> inputs = new CopyOnWriteArrayList<>();
        Consumer<OutputEvent> projection;
        boolean isStandalone;
        Function<InboundMessage, Flux<OutputEvent>> events = input -> Flux.just(
                event(input, 1, EventType.PROGRESS, "checking"),
                event(input, 2, EventType.INTERACTION_REQUIRED, Map.of("message", "Confirm?", "interactionId", "I7",
                        "operationId", "O1", "secret", "private")));

        @Override
        public Mono<Receipt> submit(InboundMessage message) {
            throw new AssertionError("unexpected submit");
        }

        @Override
        public Flux<OutputEvent> stream(InboundMessage message) {
            return Flux.deferContextual(context -> {
                inputs.add(message);
                Flux<OutputEvent> output = events.apply(message);
                StreamBinding binding = context.get(StreamBinding.class);
                if (!isStandalone) {
                    binding.beforeAdmission().accept("G1");
                }
                binding.accepted().accept(isStandalone ? Receipt.forRun(message.messageId(), message.messageId())
                        : Receipt.forGoal(message.messageId(), "G1"));
                projection = binding.projection();
                return isStandalone ? output : output.doOnNext(projection);
            });
        }

        @Override
        public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
            throw new AssertionError("unexpected subscribe");
        }

        @Override
        public Mono<Receipt> control(ControlCommand command) {
            throw new AssertionError("unexpected control");
        }
    }
}
