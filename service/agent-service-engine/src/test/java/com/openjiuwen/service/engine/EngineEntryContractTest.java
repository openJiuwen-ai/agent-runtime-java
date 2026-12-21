/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.SessionKey;
import com.openjiuwen.service.spec.output.OutputPublisher;
import com.openjiuwen.service.spec.output.PublishReceipt;
import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import reactor.test.StepVerifier;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class EngineEntryContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final TrustedSubject OWNER = new TrustedSubject("t", "u", "s", "p");
    private static final TrustedSubject OTHER = new TrustedSubject("t", "u", "s", "other");
    private final InMemoryGoalService goals = new InMemoryGoalService();
    private final Handler handler = new Handler();
    private final DefaultRuntimeEngine engine = new DefaultRuntimeEngine(
            id -> new GoalAgentRegistration("plain".equals(id) ? null : input -> InputDecision.newGoal(),
                    () -> handler), null, goals);

    @AfterEach
    void close() {
        engine.close();
    }

    @Test
    void scopeChecksPrecedeDispatchAndReplay() {
        List<OutputEvent> first = turn(input("a", "c", "m", OWNER, Target.none()));
        String id = first.get(0).goalId();
        for (InboundMessage input : List.of(input("b", "c", "m2", OWNER, Target.goal(id)),
                input("a", "d", "m3", OWNER, Target.goal(id)), input("a", "c", "m4", OTHER, Target.goal(id)))) {
            assertThat(engine.submit(input).block(TIMEOUT).status()).isEqualTo(ReceiptStatus.REJECTED);
            denied(engine.stream(input), RuntimeErrorCode.TARGET_FORBIDDEN);
            Receipt receipt = engine.control(new ControlCommand(input.agentId(), input.sessionId(), input.messageId(),
                    input.target(), ControlAction.CANCEL_GOAL, input.subject())).block(TIMEOUT);
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.REJECTED);
            assertThat(receipt.messageId()).isEqualTo(input.messageId());
        }
        denied(engine.subscribe(SubscriptionRequest.goal("b", id, OWNER)), RuntimeErrorCode.TARGET_FORBIDDEN);
        denied(engine.subscribe(SubscriptionRequest.goal("a", id, OTHER)), RuntimeErrorCode.TARGET_FORBIDDEN);
        denied(engine.stream(input("a", "c", "r", OWNER, new Target(id, null, "i", "o"))),
                RuntimeErrorCode.UNSUPPORTED);
        assertThat(handler.calls).hasValue(1);
        Receipt accepted = engine.control(new ControlCommand("a", "c", "pause", Target.goal(id),
                ControlAction.PAUSE_GOAL, OWNER)).block(TIMEOUT);
        assertThat(accepted.status()).isEqualTo(ReceiptStatus.ACCEPTED);
        assertThat(accepted.messageId()).isEqualTo("pause");
    }

    @Test
    void revocationStopsReplayAndHidesPreviouslyAcceptedReceipts() {
        AtomicBoolean allowed = new AtomicBoolean(true);
        var secured = new DefaultRuntimeEngine(agent -> new GoalAgentRegistration(input -> InputDecision.newGoal(),
                () -> handler), null, new InMemoryGoalService(), 2, Clock.systemUTC(), 1,
                request -> allowed.get() ? AuthorizationResult.allow() : AuthorizationResult.deny("revoked"));
        try {
            InboundMessage original = input("a", "c", "m", OWNER, Target.none());
            String goal = secured.stream(original).collectList().block(TIMEOUT).get(0).goalId();
            StepVerifier.create(secured.subscribe(SubscriptionRequest.goal("a", goal, OWNER)))
                    .assertNext(event -> allowed.set(false))
                    .expectErrorMatches(error -> error instanceof EngineRequestException rejection
                            && RuntimeErrorCode.TARGET_FORBIDDEN.equals(rejection.getError().code()))
                    .verify(TIMEOUT);
            Receipt replay = secured.submit(original).block(TIMEOUT);
            assertThat(replay.status()).isEqualTo(ReceiptStatus.REJECTED);
            assertThat(replay.goalId()).isNull();
            denied(secured.stream(input("a", "c", "next", OWNER, Target.goal(goal))),
                    RuntimeErrorCode.TARGET_FORBIDDEN);
            assertThat(handler.calls).hasValue(1);
        } finally {
            secured.close();
        }
    }

    @Test
    void duplicatesAreScopedAndSessionRecordsAreIsolated() {
        InboundMessage one = input("a", "c", "m", OWNER, Target.none());
        String first = turn(one).get(0).goalId();
        assertThat(engine.submit(one).block(TIMEOUT).goalId()).isEqualTo(first);
        denied(engine.stream(one), RuntimeErrorCode.DUPLICATE_INPUT);
        Receipt conflict = engine.submit(input("a", "c", "m", OWNER, Target.goal("other"))).block(TIMEOUT);
        assertThat(conflict.status()).isEqualTo(ReceiptStatus.REJECTED);
        assertThat(conflict.goalId()).isNull();
        String second = turn(input("a", "c", "m", OTHER, Target.none())).get(0).goalId();
        assertThat(second).isNotEqualTo(first);
        assertThat(handler.calls).hasValue(2);
        SessionKey key = SessionKey.of(goals.read(first));
        goals.writeSessionRecord(key, Map.of("private", "first"));
        assertThat(goals.readSessionRecord(SessionKey.of(goals.read(second)))).doesNotContainKey("private");
    }

    @Test
    void simultaneousDeliveryOfOneMessageClassifiesAndExecutesOnlyOnce() throws Exception {
        CountDownLatch classifying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger decisions = new AtomicInteger();
        var isolated = new DefaultRuntimeEngine(agent -> new GoalAgentRegistration(context -> {
            decisions.incrementAndGet();
            classifying.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return InputDecision.newGoal();
        }, () -> handler), null, new InMemoryGoalService());
        try {
            InboundMessage input = input("a", "c", "same", OWNER, Target.none());
            var original = isolated.stream(input).collectList().toFuture();
            assertThat(classifying.await(3, TimeUnit.SECONDS)).isTrue();
            denied(isolated.stream(input), RuntimeErrorCode.DUPLICATE_INPUT);
            release.countDown();
            assertThat(original.get(4, TimeUnit.SECONDS)).extracting(OutputEvent::type)
                    .contains(EventType.GOAL_STATE, EventType.RESULT);
            assertThat(decisions).hasValue(1);
            assertThat(handler.calls).hasValue(1);
        } finally {
            release.countDown();
            isolated.close();
        }
    }

    @Test
    void twoGoalsCanRunTogetherButFollowUpOfOneGoalCannotReenter() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch followUp = new CountDownLatch(1);
        handler.onCall = observer -> {
            if (handler.calls.get() > 2) {
                followUp.countDown();
                return;
            }
            entered.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        };
        try {
            Receipt first = engine.submit(input("a", "c", "1", OWNER, Target.none())).block(TIMEOUT);
            Receipt second = engine.submit(input("a", "c", "2", OWNER, Target.none())).block(TIMEOUT);
            assertThat(second.goalId()).isNotEqualTo(first.goalId());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            Target target = Target.goal(first.goalId());
            denied(engine.stream(input("a", "c", "3", OWNER, target)), RuntimeErrorCode.OVERLOADED);
            Receipt queued = engine.submit(input("a", "c", "4", OWNER, target)).block(TIMEOUT);
            assertThat(queued.goalId()).isEqualTo(first.goalId());
            assertThat(handler.calls).hasValue(2);
        } finally {
            release.countDown();
        }
        assertThat(followUp.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(handler.calls).hasValue(3);
    }

    @Test
    void publisherIsBoundToTheRunAndDoesNotChangeItsResult() {
        handler.onCall = observer -> {
            OutputPublisher publisher = observer.outputPublisher().orElseThrow();
            handler.reference = publisher;
            assertThat(publish(publisher, EventType.RESULT, "unsafe")).isEqualTo(PublishReceipt.REJECTED);
            assertThat(publish(publisher, EventType.CUSTOM, Map.of("raw", "x"))).isEqualTo(PublishReceipt.REJECTED);
            assertThat(publish(publisher, EventType.PROGRESS, "first")).isEqualTo(PublishReceipt.ACCEPTED);
            assertThat(publish(publisher, EventType.MESSAGE, "note")).isEqualTo(PublishReceipt.ACCEPTED);
            assertThat(publish(publisher, EventType.CUSTOM, Map.of("event", "service_recommendation",
                    "content", "search flights"))).isEqualTo(PublishReceipt.ACCEPTED);
        };
        List<OutputEvent> events = turn(input("plain", "c", "msg", OWNER, Target.none()));
        assertThat(events).allMatch(event -> "msg".equals(event.messageId()) && event.goalId() == null);
        assertThat(events).extracting(OutputEvent::type).containsExactly(EventType.RUN_STATE, EventType.PROGRESS,
                EventType.MESSAGE, EventType.CUSTOM, EventType.RESULT, EventType.RUN_STATE);
        assertThat(events.get(2).payload()).isEqualTo(Map.of("event", "message", "content", "note"));
        assertThat(events.get(4).payload()).isEqualTo("answer");
        assertThat(publish(handler.reference, EventType.MESSAGE, "late")).isEqualTo(PublishReceipt.UNAVAILABLE);
        String run = engine.submit(input("plain", "c", "msg", OWNER, Target.none())).block(TIMEOUT).runId();
        assertThat(events).allMatch(event -> run.equals(event.runId()));
        denied(engine.subscribe(SubscriptionRequest.run("another", run, OWNER)), RuntimeErrorCode.TARGET_FORBIDDEN);
        denied(engine.subscribe(SubscriptionRequest.run("plain", run, OTHER)), RuntimeErrorCode.TARGET_FORBIDDEN);
        assertThat(engine.subscribe(SubscriptionRequest.run("plain", run, OWNER)).collectList().block(TIMEOUT))
                .extracting(OutputEvent::type).containsExactly(EventType.RUN_STATE, EventType.RESULT, EventType.RUN_STATE);
    }

    @Test
    void chunkOnlyResponseRetainsTheWholeAnswerWithoutDisplayMessages() {
        handler.chunksOnly = true;
        handler.onCall = observer -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "hello"));
            publish(observer.outputPublisher().orElseThrow(), EventType.MESSAGE, "not a chunk");
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, " world"));
        };
        var events = turn(input("plain", "c", "chunks", OWNER, Target.none()));
        assertThat(events).filteredOn(event -> event.type() == EventType.RESULT)
                .extracting(OutputEvent::payload).containsExactly("hello world");
    }

    @Test
    void liveBacklogAndReplayWindowAreBoundedIndependently() {
        EventLog log = new EventLog("g", () -> false);
        var slow = log.stream(null);
        for (int i = 0; i < EventLog.HISTORY_LIMIT + 1; i++) {
            log.emit("r", "m", EventType.RESULT, i);
        }
        denied(slow.onBackpressureDrop().filter(event -> false), RuntimeErrorCode.OVERLOADED);
        denied(log.stream(0L), RuntimeErrorCode.EVENT_GAP);
        var replay = log.stream(511L);
        log.emit("r", "m", EventType.PROGRESS, "live");
        log.completeAll();
        assertThat(replay.collectList().block(TIMEOUT)).extracting(OutputEvent::sequence)
                .containsExactly(512L, 513L, 514L);
    }

    private static PublishReceipt publish(OutputPublisher output, EventType type, Object content) {
        return output.publish(type, content).toCompletableFuture().join();
    }

    private static void denied(reactor.core.publisher.Flux<OutputEvent> events, String code) {
        StepVerifier.create(events).expectErrorMatches(error -> error instanceof EngineRequestException rejection
                && code.equals(rejection.getError().code())).verify(TIMEOUT);
    }

    private List<OutputEvent> turn(InboundMessage message) {
        return engine.stream(message).collectList().block(TIMEOUT);
    }

    private static InboundMessage input(String agent, String session, String message, TrustedSubject subject,
            Target target) {
        return new InboundMessage(agent, session, message, subject, List.of(ContentPart.text(message)), target,
                Trigger.USER_INPUT, Map.of());
    }

    private static final class Handler implements AgentHandler {
        private final AtomicInteger calls = new AtomicInteger();
        private Consumer<GoalRunObserver> onCall = ignored -> { };
        private OutputPublisher reference;
        private boolean chunksOnly;

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            calls.incrementAndGet();
            onCall.accept((GoalRunObserver) observer);
            if (chunksOnly) {
                observer.onComplete();
            } else {
                observer.onComplete(new QueryResponse("answer", request.getConversationId()));
            }
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException();
        }
    }
}
