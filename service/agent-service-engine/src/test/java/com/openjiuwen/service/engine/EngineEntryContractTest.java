/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalInputClassifier;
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
import com.openjiuwen.service.spec.output.OutputPublisher;
import com.openjiuwen.service.spec.output.PublishReceipt;
import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import reactor.test.StepVerifier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Exercises admission, replay and execution through the public engine contract.
 *
 * @since 0.1.6
 */
class EngineEntryContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final TrustedSubject OWNER = new TrustedSubject("t", "u", "s", "p");
    private static final TrustedSubject OTHER = new TrustedSubject("t", "u", "s", "other");

    private final InMemoryGoalService goals = new InMemoryGoalService();
    private final Handler handler = new Handler();
    private final AtomicBoolean allowed = new AtomicBoolean(true);
    private GoalInputClassifier classifier = input -> InputDecision.newGoal();
    private final DefaultRuntimeEngine engine = new DefaultRuntimeEngine(
            id -> new GoalAgentRegistration("plain".equals(id) ? null : classifier, () -> handler),
            null, goals, 2, Clock.systemUTC(), 2,
            request -> allowed.get() ? AuthorizationResult.allow() : AuthorizationResult.deny("revoked"));

    @AfterEach
    void close() {
        engine.close();
    }

    @Test
    void scopeChecksPrecedeDispatchAndReplay() {
        List<OutputEvent> first = turn(message("m"));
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
    }

    @Test
    void revocationStopsReplayAndHidesAcceptedReceipts() {
        InboundMessage original = message("m");
        String goal = turn(original).get(0).goalId();
        StepVerifier.create(engine.subscribe(SubscriptionRequest.goal("a", goal, OWNER)))
                .assertNext(event -> allowed.set(false))
                .expectErrorMatches(error -> rejected(error, RuntimeErrorCode.TARGET_FORBIDDEN)).verify(TIMEOUT);
        Receipt replay = engine.submit(original).block(TIMEOUT);
        assertThat(replay.status()).isEqualTo(ReceiptStatus.REJECTED);
        assertThat(replay.goalId()).isNull();
        denied(engine.stream(input("a", "c", "next", OWNER, Target.goal(goal))), RuntimeErrorCode.TARGET_FORBIDDEN);
        assertThat(handler.calls).hasValue(1);
    }

    @Test
    void duplicatesAreScopedAndSessionRecordsAreIsolated() {
        InboundMessage one = message("m");
        String first = turn(one).get(0).goalId();
        assertThat(engine.submit(one).block(TIMEOUT).goalId()).isEqualTo(first);
        denied(engine.stream(one), RuntimeErrorCode.DUPLICATE_INPUT);
        Receipt conflict = engine.submit(input("a", "c", "m", OWNER, Target.goal("other"))).block(TIMEOUT);
        assertThat(conflict.status()).isEqualTo(ReceiptStatus.REJECTED);
        assertThat(conflict.goalId()).isNull();
        String second = turn(input("a", "c", "m", OTHER, Target.none())).get(0).goalId();
        assertThat(second).isNotEqualTo(first);
        assertThat(handler.calls).hasValue(2);
        goals.writeSessionRecord(goals.read(first).sessionKey(), Map.of("private", "first"));
        assertThat(goals.readSessionRecord(goals.read(second).sessionKey())).doesNotContainKey("private");
    }

    @Test
    void revokedGoalsAreExcludedFromChoicesAndCannotBeSelected() {
        String id = turn(message("create")).get(0).goalId();
        var choice = new Clarification.Choice(id, "A");
        classifier = context -> {
            assertThat(context.openGoals()).hasSize(allowed.get() ? 1 : 0);
            return InputDecision.clarify(new Clarification("Which?", List.of(choice)));
        };
        assertThat(turn(message("ask")))
                .extracting(OutputEvent::type).contains(EventType.CLARIFICATION_REQUIRED);
        allowed.set(false);
        denied(engine.stream(message("1")), RuntimeErrorCode.TARGET_FORBIDDEN);
        denied(engine.stream(message("ask2")), RuntimeErrorCode.TARGET_FORBIDDEN);
        classifier = context -> InputDecision.continueGoal(id);
        denied(engine.stream(message("follow")), RuntimeErrorCode.TARGET_FORBIDDEN);
        assertThat(handler.calls).hasValue(1);
    }

    @Test
    void onlyIdenticalControlsReplayTheOriginalReceipt() {
        String first = turn(message("create1")).get(0).goalId();
        String second = turn(message("create2")).get(0).goalId();
        var pause = new ControlCommand("a", "c", "op", Target.goal(first), ControlAction.PAUSE_GOAL, OWNER);
        Receipt accepted = engine.control(pause).block(TIMEOUT);
        assertThat(accepted.status()).isEqualTo(ReceiptStatus.ACCEPTED);
        assertThat(accepted.messageId()).isEqualTo("op");
        assertThat(engine.control(pause).block(TIMEOUT)).isEqualTo(accepted);
        for (ControlCommand conflict : List.of(
                new ControlCommand("a", "c", "op", Target.goal(second), ControlAction.PAUSE_GOAL, OWNER),
                new ControlCommand("a", "c", "op", Target.goal(first), ControlAction.CANCEL_GOAL, OWNER))) {
            assertThat(engine.control(conflict).block(TIMEOUT).status()).isEqualTo(ReceiptStatus.REJECTED);
        }
        denied(engine.stream(input("a", "c", "op", OWNER, Target.goal(first))), RuntimeErrorCode.DUPLICATE_INPUT);
        assertThat(engine.subscribe(SubscriptionRequest.goal("a", first, OWNER))
                .filter(event -> "op".equals(event.messageId()) && event.type() == EventType.RESULT)
                .blockFirst(TIMEOUT)).isNotNull();
        assertThat(handler.calls).hasValue(3);
    }

    @Test
    void concurrentRetriesAfterClassificationFailureExecuteOnlyOnce() throws Exception {
        var input = message("same");
        classifier = context -> {
            throw new IllegalStateException("classifier unavailable");
        };
        StepVerifier.create(engine.stream(input)).expectErrorMessage("classifier unavailable").verify(TIMEOUT);

        CountDownLatch classifying = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        AtomicInteger decisions = new AtomicInteger();
        classifier = context -> {
            decisions.incrementAndGet();
            classifying.countDown();
            release.orTimeout(5, TimeUnit.SECONDS).join();
            return InputDecision.newGoal();
        };
        var original = engine.stream(input).collectList().toFuture();
        try {
            assertThat(classifying.await(3, TimeUnit.SECONDS)).isTrue();
            denied(engine.stream(input), RuntimeErrorCode.DUPLICATE_INPUT);
        } finally {
            release.complete(null);
        }
        var events = original.get(4, TimeUnit.SECONDS);
        assertThat(events).extracting(OutputEvent::type).contains(EventType.RESULT);
        var receipt = engine.submit(input).block(TIMEOUT);
        assertThat(receipt.status()).isEqualTo(ReceiptStatus.ACCEPTED);
        assertThat(receipt.goalId()).isEqualTo(events.get(0).goalId());
        denied(engine.stream(input), RuntimeErrorCode.DUPLICATE_INPUT);
        assertThat(decisions).hasValue(1);
        assertThat(handler.calls).hasValue(1);
    }

    @Test
    void twoGoalsCanRunTogetherButFollowUpOfOneGoalCannotReenter() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        var release = new CompletableFuture<Void>();
        handler.onCall = observer -> {
            entered.countDown();
            release.orTimeout(5, TimeUnit.SECONDS).join();
        };
        Receipt first;
        try {
            first = engine.submit(message("1")).block(TIMEOUT);
            Receipt second = engine.submit(message("2")).block(TIMEOUT);
            assertThat(second.goalId()).isNotEqualTo(first.goalId());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            Target target = Target.goal(first.goalId());
            denied(engine.stream(input("a", "c", "3", OWNER, target)), RuntimeErrorCode.OVERLOADED);
            Receipt queued = engine.submit(input("a", "c", "4", OWNER, target)).block(TIMEOUT);
            assertThat(queued.goalId()).isEqualTo(first.goalId());
            assertThat(handler.calls).hasValue(2);
        } finally {
            release.complete(null);
        }
        assertThat(engine.subscribe(SubscriptionRequest.goal("a", first.goalId(), OWNER))
                .filter(event -> "4".equals(event.messageId()) && event.type() == EventType.RESULT)
                .blockFirst(TIMEOUT)).isNotNull();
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
                .extracting(OutputEvent::type).containsExactly(EventType.RUN_STATE, EventType.RESULT,
                        EventType.RUN_STATE);
    }

    @Test
    void chunkOnlyResponseRetainsTheWholeAnswerWithoutDisplayMessages() {
        handler.answer = null;
        handler.onCall = observer -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "hello"));
            publish(observer.outputPublisher().orElseThrow(), EventType.MESSAGE, "not a chunk");
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, " world"));
        };
        assertAnswer("chunks", "hello world");
    }

    @Test
    void publicJsonChunksStayLiteralInTheResultAndReplay() {
        String json = "{\"name\":\"Paris\"}";
        handler.onCall = observer -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "{\"name\":"));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "\"Paris\"}"));
        };
        handler.answer = null;
        assertAnswer("chunks", json);
        handler.answer = json;
        assertAnswer("repeated", json);
        handler.answer = Map.of("output", json, "token", "secret");
        assertAnswer("wrapped", json);
        handler.answer = Map.of("output", "corrected");
        assertAnswer("corrected", "corrected");
    }

    @Test
    void onlyKnownAnswerContainersReachThePublicResultAndReplay() {
        handler.answer = Map.of("payload", Map.of("output", "{\"payload\":{\"output\":\"done\"}}", "token", "secret"));
        assertAnswer("nested", "done");
        handler.answer = "{\"token\":\"secret\"}";
        assertAnswer("private", "");
    }

    private void assertAnswer(String message, String expected) {
        var events = turn(input("plain", "c", message, OWNER, Target.none()));
        var replay = engine.subscribe(SubscriptionRequest.run("plain", events.get(0).runId(), OWNER))
                .collectList().block(TIMEOUT);
        for (var stream : List.of(events, replay)) {
            assertThat(stream).filteredOn(event -> event.type() == EventType.RESULT)
                    .extracting(OutputEvent::payload).containsExactly(expected);
        }
    }

    @Test
    void oversizedUtf8ChunksCannotBecomeASuccessfulPartialAnswer() {
        handler.answer = null;
        handler.onCall = observer -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "界".repeat(349_525)));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "文"));
        };
        var events = turn(input("plain", "c", "large", OWNER, Target.none()));
        assertThat(events).extracting(OutputEvent::type).contains(EventType.ERROR).doesNotContain(EventType.RESULT);
    }

    @Test
    void liveBacklogAndReplayWindowAreBoundedIndependently() {
        EventLog log = new EventLog("g");
        StepVerifier.create(log.stream(null), 0)
                .then(() -> {
                    for (int i = 0; i < EventLog.HISTORY_LIMIT + 1; i++) {
                        log.emit("r", "m", EventType.RESULT, i);
                    }
                })
                .thenRequest(Long.MAX_VALUE)
                .thenConsumeWhile(event -> true)
                .expectErrorMatches(error -> rejected(error, RuntimeErrorCode.OVERLOADED)).verify(TIMEOUT);
        denied(log.stream(0L), RuntimeErrorCode.EVENT_GAP);
        long cursor = EventLog.HISTORY_LIMIT - 1L;
        StepVerifier.create(log.stream(cursor))
                .assertNext(event -> assertThat(event.sequence()).isEqualTo(cursor + 1))
                .assertNext(event -> assertThat(event.sequence()).isEqualTo(cursor + 2))
                .then(() -> log.emit("r", "m", EventType.PROGRESS, "live"))
                .assertNext(event -> assertThat(event.sequence()).isEqualTo(cursor + 3))
                .then(log::completeAll).expectComplete().verify(TIMEOUT);
    }

    private static PublishReceipt publish(OutputPublisher output, EventType type, Object content) {
        return output.publish(type, content).toCompletableFuture().join();
    }

    private static void denied(reactor.core.publisher.Flux<OutputEvent> events, String code) {
        StepVerifier.create(events).expectErrorMatches(error -> rejected(error, code)).verify(TIMEOUT);
    }

    private static boolean rejected(Throwable error, String code) {
        return error instanceof EngineRequestException rejection && code.equals(rejection.getError().code());
    }

    private static InboundMessage message(String id) {
        return input("a", "c", id, OWNER, Target.none());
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
        private Object answer = "answer";

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            calls.incrementAndGet();
            onCall.accept(assertInstanceOf(GoalRunObserver.class, observer));
            if (answer == null) {
                observer.onComplete();
            } else {
                observer.onComplete(new QueryResponse(answer, request.getConversationId()));
            }
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException();
        }
    }
}
