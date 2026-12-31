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
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalInputClassifier;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RemoteCall;
import com.openjiuwen.service.spec.engine.RemoteCallRequest;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RemoteOutcome;
import com.openjiuwen.service.spec.engine.RemoteResult;
import com.openjiuwen.service.spec.engine.RemoteResultSink;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Contract tests of {@link DefaultRuntimeEngine} for what the review of the first version found:
 * controls, scheduling under capacity, the identity of a subject, remote results, resources of a
 * closed goal and the replacement of the goal service.
 *
 * @since 0.1.6
 */
class DefaultRuntimeEngineContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final TrustedSubject USER = new TrustedSubject("tenant-1", "user-1", "space-1", null);

    private static final TrustedSubject OTHER = new TrustedSubject("tenant-1", "user-2", "space-1", null);

    private final Agent agent = new Agent();

    private final InMemoryGoalService goals = new InMemoryGoalService();

    private final Remote remote = new Remote();

    private final List<DefaultRuntimeEngine> engines = new ArrayList<>();

    @AfterEach
    void tearDown() {
        engines.forEach(DefaultRuntimeEngine::close);
    }

    private DefaultRuntimeEngine engine(int capacity) {
        DefaultRuntimeEngine engine = new DefaultRuntimeEngine(id -> "agent-1".equals(id) ? registration(agent) : null,
                remote,
                goals, capacity, java.time.Clock.systemUTC());
        engines.add(engine);
        return engine;
    }

    private static InboundMessage user(String session, String id, String text, TrustedSubject subject) {
        return InboundMessage.userInput("agent-1", session, id, subject,
                List.of(com.openjiuwen.service.spec.engine.ContentPart.text(text)));
    }

    private static List<OutputEvent> turn(DefaultRuntimeEngine engine, InboundMessage message) {
        List<OutputEvent> events = engine.stream(message).collectList().block(TIMEOUT);
        assertThat(events).as("events of the turn").isNotNull();
        return events;
    }

    @Nested
    @DisplayName("controls")
    class Controls {
        @Test
        void controlSelectionKeepsActionAndRejectsForeignGoals() {
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            String first = turn(engine, user("s", "m1", "hotel", USER)).get(0).goalId();
            String second = turn(engine, user("s", "m2", "flight", USER)).get(0).goalId();
            agent.decision = context -> DefaultGoalInputClassifier.parse("""
                    {"action":"CANCEL","goalId":""}
                    """, context.openGoals());
            List<OutputEvent> question = turn(engine, user("s", "m3", "cancel it", USER));
            assertThat(question).extracting(OutputEvent::type).contains(EventType.CLARIFICATION_REQUIRED);
            turn(engine, user("s", "m4", "2", USER));
            assertThat(agent.requests.get(2).getMetadata()).containsEntry("runtime.goalId", second)
                    .containsEntry("runtime.control", "CANCEL_GOAL");
            agent.decision = context -> InputDecision.clarify(new Clarification("choose",
                    List.of(new Clarification.Choice(first, "hotel"))));
            assertThat(engine.submit(user("different", "m5", "choose", USER)).block(TIMEOUT).status())
                    .isEqualTo(ReceiptStatus.REJECTED);
        }

        @Test
        void ambiguousControlCannotSelectTheFirstWaitingGoal() {
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.interrupt = request -> Map.of("message", "Confirm?");
            turn(engine, user("s", "m1", "hotel", USER));
            turn(engine, user("s", "m2", "flight", USER));
            Receipt receipt = engine.submit(new InboundMessage("agent-1", "s", "stop", USER,
                    List.of(), Target.none(), Trigger.CONTROL, Map.of("runtime.control", "CANCEL_GOAL")))
                    .block(TIMEOUT);
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.REJECTED);
            assertThat(agent.requests).hasSize(2);
        }

        @Test
        void runningGoalReceivesClassifiedControlAtTheNextBoundary() throws Exception {
            agent.hasGoals = true;
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch stopped = new CountDownLatch(1);
            agent.onRun = observer -> {
                if (agent.requests.size() == 1) {
                    started.countDown();
                    long deadline = System.nanoTime() + TIMEOUT.toNanos();
                    while (!observer.isCancelled() && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    if (observer.isCancelled()) {
                        stopped.countDown();
                    }
                }
            };
            DefaultRuntimeEngine engine = engine(1);
            String id = engine.submit(user("s", "m1", "book", USER)).block(TIMEOUT).goalId();
            assertThat(started.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            agent.decision = context -> InputDecision.controlGoal(id, ControlAction.CANCEL_GOAL);
            turn(engine, user("s", "m2", "cancel the booking task", USER));
            assertThat(stopped.getCount()).isZero();
            assertThat(agent.requests).hasSize(2);
            assertThat(agent.requests.get(1).getMetadata()).containsEntry("runtime.control", "CANCEL_GOAL");
        }

        @Test
        void closingWhileAControlIsQueuedReportsThatTheControlDidNotRun() throws Exception {
            agent.hasGoals = true;
            agent.goalService = goals;
            agent.shouldCloseOnFirstRun = true;
            CountDownLatch entered = new CountDownLatch(1);
            agent.onRun = observer -> {
                entered.countDown();
                long deadline = System.nanoTime() + TIMEOUT.toNanos();
                while (!observer.isCancelled() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            };
            DefaultRuntimeEngine engine = engine(1);
            String id = engine.submit(user("s", "m1", "book", USER)).block(TIMEOUT).goalId();
            assertThat(entered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            Receipt receipt = engine.submit(new InboundMessage("agent-1", "s", "stop", USER,
                    List.of(), Target.goal(id), Trigger.CONTROL, Map.of("runtime.control", "CANCEL_GOAL")))
                    .block(TIMEOUT);
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.ACCEPTED);
            var events = engine.subscribe(SubscriptionRequest.goal("agent-1", id, USER)).collectList().block(TIMEOUT);
            assertThat(events).anyMatch(event -> "stop".equals(event.messageId()) && event.type() == EventType.ERROR);
            assertThat(agent.requests).hasSize(1);
            assertThat(agent.released).containsExactly(id);
        }

        @Test
        void control_namedGoalWithoutAction_pausesAndDoesNotCancel() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.interrupt = request -> Map.of("message", "Confirm?");
            String goalId = turn(engine, user("s", "m1", "book", USER)).get(0).goalId();
            InboundMessage control = new InboundMessage("agent-1", "s", "c1", USER,
                    List.of(com.openjiuwen.service.spec.engine.ContentPart.text("pause")),
                    Target.goal(goalId), Trigger.CONTROL, Map.of());

            // When
            turn(engine, control);

            // Then: the pause the caller asked for reaches the agent, not a cancellation.
            assertThat(agent.requests).hasSize(2);
            assertThat(agent.requests.get(1).getMetadata().get("runtime.control"))
                    .isEqualTo(ControlAction.PAUSE_GOAL.name());
        }

        @Test
        void control_withUnknownAction_isRejectedBeforeTheAgent() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            InboundMessage control = new InboundMessage("agent-1", "s", "c1", USER,
                    List.of(com.openjiuwen.service.spec.engine.ContentPart.text("explode")), Target.none(),
                            Trigger.CONTROL,
                    Map.of());

            // When + Then
            StepVerifier.create(engine.stream(control)).expectErrorSatisfies(error -> {
                assertThat(error).isInstanceOf(EngineRequestException.class);
                assertThat(assertInstanceOf(EngineRequestException.class, error).getError().code())
                        .isEqualTo(RuntimeErrorCode.INVALID_INPUT);
            }).verify(TIMEOUT);
            assertThat(agent.requests).isEmpty();
        }

        @Test
        void pauseWhileARemoteCapabilityAsks_isNotSentToTheRemoteCapability() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            agent.decision = context -> context.openGoals().isEmpty() ? InputDecision.newGoal()
                    : InputDecision.modifyGoal(context.openGoals().get(0).goal().goalId());
            engine.submit(user("s", "m1", "book a hotel", USER)).block(TIMEOUT);
            awaitRemoteCall();
            remote.sink.accept(new RemoteResult(remote.open.get(0), RemoteOutcome.INPUT_REQUIRED, null, "price?"));

            // When: the user pauses instead of answering the price question
            turn(engine, user("s", "m2", "暂停", USER));

            // Then: the words are not an answer; the question is dropped and the agent is asked.
            assertThat(remote.answers).isEmpty();
            assertThat(remote.cancelled).hasSize(1);
            assertThat(agent.requests).hasSize(2);
            assertThat(agent.requests.get(1).getMetadata().get("runtime.inputKind")).isEqualTo("MODIFICATION");
        }

        @Test
        void answerWhileARemoteCapabilityAsks_reachesTheRemoteCapability() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            agent.decision = context -> context.openGoals().isEmpty() ? InputDecision.newGoal()
                    : InputDecision.continueGoal(context.openGoals().get(0).goal().goalId());
            engine.submit(user("s", "m1", "book a hotel", USER)).block(TIMEOUT);
            awaitRemoteCall();
            remote.sink.accept(new RemoteResult(remote.open.get(0), RemoteOutcome.INPUT_REQUIRED, null, "price?"));

            // When
            turn(engine, user("s", "m2", "yes", USER));

            // Then
            assertThat(remote.answers).containsExactly("yes");
            assertThat(remote.cancelled).isEmpty();
        }
    }

    @Nested
    @DisplayName("scheduling")
    class Scheduling {
        @Test
        void queuedGoalRunsBeforeTheNextInputOfTheActiveGoal() throws Exception {
            agent.hasGoals = true;
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch calls = new CountDownLatch(3);
            agent.blocked = () -> {
                started.countDown();
                try {
                    release.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                calls.countDown();
            };
            try {
            DefaultRuntimeEngine engine = engine(1);
                Receipt first = engine.submit(user("s", "m1", "hotel", USER)).block(TIMEOUT);
                assertThat(started.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
                engine.submit(user("s", "m2", "flight", USER)).block(TIMEOUT);
                engine.submit(new InboundMessage("agent-1", "s", "m3", USER,
                        user("s", "m3", "add breakfast", USER).content(), Target.goal(first.goalId()),
                        Trigger.USER_INPUT, Map.of())).block(TIMEOUT);
            } finally {
                release.countDown();
            }
            assertThat(calls.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            assertThat(agent.requests).extracting(request -> request.getMessages().get(0).get("content"))
                    .containsExactly("hotel", "flight", "add breakfast");
        }

        @Test
        void threeSessions_atCapacityOne_allRun() throws Exception {
            // Given: one run at a time; the first run blocks until the others are submitted
            DefaultRuntimeEngine engine = engine(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch firstStarted = new CountDownLatch(1);
            agent.blocked = () -> {
                firstStarted.countDown();
                try {
                    release.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            };

            // When
            engine.submit(user("a", "a1", "first", USER)).block(TIMEOUT);
            assertThat(firstStarted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            Receipt second = engine.submit(user("b", "b1", "second", USER)).block(TIMEOUT);
            Receipt third = engine.submit(user("c", "c1", "third", USER)).block(TIMEOUT);
            release.countDown();

            // Then: every accepted input runs, also the one of the session that queued last
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (agent.requests.size() < 3 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(agent.requests).extracting(request -> request.getMessages().get(0).get("content"))
                    .containsExactlyInAnyOrder("first", "second", "third");
            assertThat(second.status()).isEqualTo(ReceiptStatus.ACCEPTED);
            assertThat(third.status()).isEqualTo(ReceiptStatus.ACCEPTED);
        }
    }

    @Nested
    @DisplayName("entry points")
    class EntryPoints {
        @Test
        void submit_inputToClarify_asksTheUserAndDoesNotRunTheAgent() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.decision = context -> InputDecision.clarify(new Clarification("Which one?", List.of()));

            // When
            Receipt receipt = engine.submit(user("s", "m1", "that one", USER)).block(TIMEOUT);
            List<OutputEvent> events = engine.subscribe(SubscriptionRequest.run("agent-1", receipt.runId(), USER))
                    .collectList()
                    .block(TIMEOUT);

            // Then: the question is the whole outcome; the agent is not asked to run
            assertThat(events).extracting(OutputEvent::type).containsExactly(EventType.CLARIFICATION_REQUIRED);
            assertThat(agent.requests).isEmpty();
        }

        @Test
        void submit_goallessAgentThatEndsAtOnce_canBeSubscribedAfterwards() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.answer = request -> "hello";

            // When
            Receipt receipt = engine.submit(user("s", "m1", "hi", USER)).block(TIMEOUT);
            List<OutputEvent> events = engine.subscribe(SubscriptionRequest.run("agent-1", receipt.runId(), USER))
                    .collectList()
                    .block(TIMEOUT);

            // Then
            assertThat(events).extracting(OutputEvent::type).contains(EventType.RESULT);
        }

        @Test
        void stream_slowPlacement_doesNotHoldTheThreadOfTheCaller() throws Exception {
            // Given: placing the input takes as long as the test wants
            agent.hasGoals = true;
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            agent.decision = context -> {
                started.countDown();
                try {
                    release.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return InputDecision.newGoal();
            };

            // When
            long before = System.nanoTime();
            agent.answer = request -> "done";
            DefaultRuntimeEngine engine = engine(4);
            Flux<OutputEvent> stream = engine.stream(user("s", "m1", "hi", USER));
            stream.subscribe();
            long returned = System.nanoTime() - before;
            assertThat(started.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            release.countDown();

            // Then: subscribing returned at once; the placement runs on a thread of the engine
            assertThat(Duration.ofNanos(returned)).isLessThan(Duration.ofSeconds(2));
        }

        @Test
        void numberAfterAClarification_continuesTheGoalOfThatNumber() {
            // Given: the agent asks which of two goals an input belongs to
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.decision = context -> context.openGoals().size() < 2 ? InputDecision.newGoal()
                    : InputDecision.clarify(new Clarification("Which one?", context.openGoals().stream()
                            .map(goal -> new Clarification.Choice(goal.goal().goalId(), goal.goal().description()))
                            .toList()));
            String first = turn(engine, user("s", "m1", "book a hotel", USER)).get(0).goalId();
            String second = turn(engine, user("s", "m2", "book a flight", USER)).get(0).goalId();
            List<OutputEvent> question = turn(engine, user("s", "m3", "that one", USER));
            int placements = agent.decisions.size();

            // When: the user answers with the number of the first goal
            agent.answer = request -> "continued";
            List<OutputEvent> events = turn(engine, user("s", "m4", "1", USER));

            // Then: the input goes to that goal without asking the agent to place it again
            assertThat(question).extracting(OutputEvent::type).contains(EventType.CLARIFICATION_REQUIRED);
            assertThat(events).allMatch(event -> first.equals(event.goalId()));
            assertThat(agent.decisions).hasSize(placements);
            assertThat(agent.requests).hasSize(3);
            assertThat(agent.requests.get(2).getMetadata().get("runtime.goalId")).isEqualTo(first);
            // The input that could not be placed is what the goal receives, not the number.
            assertThat(agent.requests.get(2).getMessages().get(0).get("content")).isEqualTo("that one");
            assertThat(second).isNotEqualTo(first);
        }

        @Test
        void wordsAfterAClarification_arePlacedByTheAgent() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.decision = context -> context.openGoals().isEmpty() ? InputDecision.newGoal()
                    : InputDecision.clarify(new Clarification("Which one?", List.of(
                            new Clarification.Choice(context.openGoals().get(0).goal().goalId(), "book"))));
            turn(engine, user("s", "m1", "book a hotel", USER));
            turn(engine, user("s", "m2", "that one", USER));

            // When: the reply is not a number
            turn(engine, user("s", "m3", "the hotel", USER));

            // Then: the agent places it, as it places any other input
            assertThat(agent.decisions).hasSize(3);
        }

        @Test
        void unknownAgent_keepsItsErrorCode() {
            DefaultRuntimeEngine engine = engine(4);
            InboundMessage message = new InboundMessage("agent-x", "s", "m1", USER,
                    List.of(com.openjiuwen.service.spec.engine.ContentPart.text("hi")), Target.none(),
                            Trigger.USER_INPUT,
                    Map.of());
            StepVerifier.create(engine.stream(message))
                    .expectErrorSatisfies(error -> assertThat(assertInstanceOf(EngineRequestException.class, error)
                            .getError().code())
                            .isEqualTo(RuntimeErrorCode.UNKNOWN_AGENT)).verify(TIMEOUT);
        }

        @Test
        void targetWithOnlyAnInteraction_isRejectedWithAnExplanation() {
            DefaultRuntimeEngine engine = engine(4);
            InboundMessage message = new InboundMessage("agent-1", "s", "m1", USER,
                    List.of(com.openjiuwen.service.spec.engine.ContentPart.text("hi")), new Target(null, null, "call-1",
                            null),
                    Trigger.USER_INPUT, Map.of());
            StepVerifier.create(engine.stream(message)).expectErrorSatisfies(error -> assertThat(
                    assertInstanceOf(EngineRequestException.class, error).getError().message())
                            .contains("within its goal")).verify(TIMEOUT);
            assertThat(agent.requests).isEmpty();
        }
    }

    @Nested
    @DisplayName("the identity of a subject")
    class Identity {
        @Test
        void history_isKeptApartForUsersOfTheSameSessionIdentifier() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            turn(engine, user("shared", "m1", "secret of user 1", USER));

            // When
            turn(engine, user("shared", "m2", "hello of user 2", OTHER));

            // Then: the model that places the second input does not read the first user's words
            assertThat(agent.decisions).hasSize(2);
            assertThat(agent.decisions.get(1).history()).isEmpty();
            assertThat(agent.decisions.get(1).openGoals()).isEmpty();
        }

        @Test
        void subscription_ofAnotherUser_isRefused() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            String goalId = turn(engine, user("s", "m1", "book", USER)).get(0).goalId();

            // When + Then
            StepVerifier.create(engine.subscribe(new SubscriptionRequest("agent-1", goalId, null, null, OTHER)))
                    .expectErrorSatisfies(error -> assertThat(assertInstanceOf(EngineRequestException.class, error)
                            .getError().code())
                            .isEqualTo(RuntimeErrorCode.TARGET_FORBIDDEN)).verify(TIMEOUT);
        }

        @Test
        void goalOfAnotherTenant_isNotOpenForTheInputOfThisOne() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            turn(engine, user("s", "m1", "book", USER));

            // When: a tenant that shares the user identifier sends an input
            turn(engine, user("s", "m2", "and a flight", new TrustedSubject("tenant-2", "user-1", "space-1", null)));

            // Then: the goal of the other tenant is not offered to the placement
            assertThat(agent.decisions.get(1).openGoals()).isEmpty();
        }
    }

    @Nested
    @DisplayName("remote results")
    class RemoteResults {
        @Test
        void results_keepTheirContent_andAFailedCallSaysSo() {
            // Given: one call answers with a structure, one fails
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            agent.remoteCalls = List.of(new RemoteCallRequest("call-1", "travel", Map.of()),
                    new RemoteCallRequest("call-2", "travel", Map.of()));
            remote.answers.add(new RemoteResult("op", RemoteOutcome.COMPLETED, Map.of("id", 42), null,
                    Map.of("leadOut", "hotel")));
            remote.answers.add(new RemoteResult("op", RemoteOutcome.FAILED, "seat taken", null,
                    Map.of("leadOut", "ignore")));

            // When
            turn(engine, user("s", "m1", "book", USER));

            // Then
            assertThat(agent.requests).hasSize(2);
            Map<?, ?> results = (Map<?, ?>) agent.requests.get(1).getMetadata().get("runtime.remoteToolResults");
            assertThat(agent.requests.get(1).getRemoteResponseMetadata())
                    .isEqualTo(Map.of("call-1", Map.of("leadOut", "hotel")));
            assertThat(results.get("call-1")).isEqualTo("{\"id\":42}");
            assertThat(String.valueOf(results.get("call-2"))).contains("\"success\":false", "seat taken");
        }

        private String pendingRemoteAfterRejectedInput(DefaultRuntimeEngine engine) {
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            agent.decision = context -> context.openGoals().isEmpty() ? InputDecision.newGoal()
                    : InputDecision.continueGoal(context.openGoals().get(0).goal().goalId());
            String goal = engine.submit(user("s", "m1", "book", USER)).block(TIMEOUT).goalId();
            awaitRemoteCall();
            assertThat(turn(engine, user("s", "m2", "extra", USER))).singleElement().satisfies(event -> {
                assertThat(event.messageId()).isEqualTo("m2");
                assertThat(event.type()).isEqualTo(EventType.ERROR);
                assertThat(assertInstanceOf(RuntimeError.class, event.payload()).code())
                        .isEqualTo(RuntimeErrorCode.INVALID_INPUT);
            });
            return goal;
        }

        @Test
        void remoteQuestionBelongsToOriginalInputAndAnswerStartsANewTurn() {
            DefaultRuntimeEngine engine = engine(4);
            String goal = pendingRemoteAfterRejectedInput(engine);
            var question = new RemoteResult(remote.open.get(0), RemoteOutcome.INPUT_REQUIRED, null, "price?");
            assertThat(remote.sink.accept(question)).isTrue();
            assertThat(remote.sink.accept(question)).isFalse();
            var event = engine.subscribe(SubscriptionRequest.goal("agent-1", goal, USER))
                    .filter(e -> e.type() == EventType.INTERACTION_REQUIRED).blockFirst(TIMEOUT);
            assertThat(event.messageId()).isEqualTo("m1");
            assertThat(turn(engine, user("s", "m3", "yes", USER)))
                    .filteredOn(e -> e.type() == EventType.RESULT)
                    .extracting(OutputEvent::messageId).containsExactly("m3");
            assertThat(remote.sink.accept(question)).isFalse();
            assertThat(remote.answers).containsExactly("yes");
        }

        @Test
        void delayedResultReentersWithOriginalInputOnce() {
            DefaultRuntimeEngine engine = engine(4);
            String goal = pendingRemoteAfterRejectedInput(engine);
            var result = new RemoteResult(remote.open.get(0), RemoteOutcome.COMPLETED, "confirmed", null);
            assertThat(remote.sink.accept(result)).isTrue();
            assertThat(remote.sink.accept(result)).isFalse();
            var reply = engine.subscribe(SubscriptionRequest.goal("agent-1", goal, USER))
                    .filter(e -> e.type() == EventType.RESULT).blockFirst(TIMEOUT);
            assertThat(reply.messageId()).isEqualTo("m1");
            assertThat(agent.requests).hasSize(2);
            assertThat(agent.requests.get(1).lastUserQuery()).isEqualTo("book");
        }

        @Test
        void secondQuestionOfARemoteCapability_isReleasedWhileTheFirstWaits() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            agent.remoteCalls = List.of(new RemoteCallRequest("call-1", "travel", Map.of()),
                    new RemoteCallRequest("call-2", "travel", Map.of()));
            engine.submit(user("s", "m1", "book", USER)).block(TIMEOUT);
            awaitRemoteCall();
            awaitRemoteCalls(2);
            List<String> operations = List.copyOf(remote.open);

            // When: both capabilities ask the user
            remote.sink.accept(new RemoteResult(operations.get(0), RemoteOutcome.INPUT_REQUIRED, null, "first?"));
            remote.sink.accept(new RemoteResult(operations.get(1), RemoteOutcome.INPUT_REQUIRED, null, "second?"));

            // Then: the second question is not left open behind the first
            List<OutputEvent> events = engine.subscribe(SubscriptionRequest.goal("agent-1", goalIdOf(agent), USER))
                    .take(Duration.ofMillis(600)).collectList().block(TIMEOUT);
            assertThat(events.stream().filter(event -> event.type() == EventType.INTERACTION_REQUIRED).count())
                    .isEqualTo(1);
            assertThat(remote.cancelled).containsExactly(operations.get(1));
        }

        @Test
        void closingTheGoal_dropsItsRemoteOperations() {
            // Given: a remote capability still works for the goal
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            agent.decision = context -> context.openGoals().isEmpty() ? InputDecision.newGoal()
                    : InputDecision.continueGoal(context.openGoals().get(0).goal().goalId());
            engine.submit(user("s", "m1", "book", USER)).block(TIMEOUT);
            awaitRemoteCall();
            String goalId = goalIdOf(agent);

            // The invoker sees the call before WAITING is committed. Wait for the committed goal revision.
            assertThat(engine.subscribe(SubscriptionRequest.goal("agent-1", goalId, USER))
                    .filter(event -> event.payload() instanceof GoalStateChange state
                            && state.kind() == GoalStateChange.Kind.WAITING)
                    .blockFirst(TIMEOUT)).isNotNull();

            // When: the agent closes the goal while the capability has not answered
            goals.commit(closed(goals.read(goalId)));
            // Closing an idle goal must not depend on the next user message.
            engine.subscribe(SubscriptionRequest.goal("agent-1", goalId, USER)).then().block(TIMEOUT);
            assertThat(agent.requests).hasSize(1);

            // Then: nothing of the goal waits for the remote capability any more
            assertThat(remote.cancelled).containsExactly(remote.open.get(0));
            assertThat(agent.released).containsExactly(goalId);
        }

        @Test
        void waitReason_changesWithTheState() {
            // Given
            DefaultRuntimeEngine engine = engine(4);
            agent.hasGoals = true;
            agent.isRemoteOnFirstRun = true;
            engine.submit(user("s", "m1", "book", USER)).block(TIMEOUT);
            awaitRemoteCall();
            String goalId = goalIdOf(agent);

            // When: the remote capability asks the user
            remote.sink.accept(new RemoteResult(remote.open.get(0), RemoteOutcome.INPUT_REQUIRED, null, "price?"));

            // Questions and results are serialized with controls on the goal queue.
            engine.subscribe(SubscriptionRequest.goal("agent-1", goalId, USER))
                    .filter(event -> event.type() == EventType.INTERACTION_REQUIRED).next().block(TIMEOUT);
            // Then: the stored reason is the one the engine knows, without another change of state
            assertThat(goals.read(goalId).getStatus()).isEqualTo(GoalStatus.WAITING);
            assertThat(goals.read(goalId).getWaitReason()).isEqualTo(GoalWaitReason.USER_INPUT);
        }
    }

    @Nested
    @DisplayName("the goal service")
    class GoalServices {
        @Test
        void proxyPreservesIntermediateWaitChangesAndSuspension() {
            GoalService real = new InMemoryGoalService();
            GoalService proxy = assertInstanceOf(GoalService.class,
                    Proxy.newProxyInstance(GoalService.class.getClassLoader(),
                    new Class<?>[] {GoalService.class}, (self, method, args) -> method.invoke(real, args)));
            DefaultRuntimeEngine engine = new DefaultRuntimeEngine(id -> registration(agent), remote, proxy);
            engines.add(engine);
            agent.hasGoals = true;
            agent.answer = request -> {
                var goal = proxy.read(assertInstanceOf(String.class, request.getMetadata().get("runtime.goalId")));
                goal.setStatus(GoalStatus.WAITING);
                goal.setWaitReason(GoalWaitReason.USER_INPUT);
                proxy.commit(goal);
                goal.setWaitReason(GoalWaitReason.EXTERNAL_RESULT);
                proxy.commit(goal);
                goal.setStatus(GoalStatus.ACTIVE);
                goal.setWaitReason(null);
                proxy.commit(goal);
                goal.setStatus(GoalStatus.SUSPENDED);
                goal.setSuspendReason(com.openjiuwen.service.spec.goal.GoalSuspendReason.USER_PAUSED);
                proxy.commit(goal);
                return "paused";
            };
            List<GoalStateChange> changes = turn(engine, user("s", "m", "book", USER)).stream()
                    .filter(event -> event.type() == EventType.GOAL_STATE)
                    .map(event -> assertInstanceOf(GoalStateChange.class, event.payload())).toList();
            assertThat(changes).extracting(GoalStateChange::kind).containsExactly(GoalStateChange.Kind.CREATED,
                    GoalStateChange.Kind.WAITING, GoalStateChange.Kind.WAITING, GoalStateChange.Kind.RESUMED,
                    GoalStateChange.Kind.SUSPENDED);
            assertThat(changes.get(2).waitReason()).isEqualTo(GoalWaitReason.EXTERNAL_RESULT);
        }

        @Test
        void proxyOfTheGoalService_stillTellsThatTheGoalClosed() {
            // Given: the service behind an interface proxy, as an audit or transaction would add
            com.openjiuwen.service.goal.DefaultGoalService real = new com.openjiuwen.service.goal.DefaultGoalService();
            GoalService proxied = assertInstanceOf(GoalService.class,
                    Proxy.newProxyInstance(GoalService.class.getClassLoader(),
                    new Class<?>[] {GoalService.class}, (proxy, method, arguments) -> method.invoke(real, arguments)));
            DefaultRuntimeEngine engine = new DefaultRuntimeEngine(id -> registration(agent), remote, proxied, 4,
                    java.time.Clock.systemUTC());
            engines.add(engine);
            agent.hasGoals = true;
            agent.goalService = proxied;
            agent.shouldCloseOnFirstRun = true;

            // When
            List<OutputEvent> events = turn(engine, user("s", "m1", "book", USER));

            // Then
            assertThat(events.stream().filter(event -> event.type() == EventType.GOAL_STATE)
                    .map(event -> assertInstanceOf(GoalStateChange.class, event.payload()).kind())
                    .toList()).containsExactly(com.openjiuwen.service.spec.engine.GoalStateChange.Kind.CREATED,
                            com.openjiuwen.service.spec.engine.GoalStateChange.Kind.CLOSED);
            assertThat(agent.released).hasSize(1);
        }
    }

    /**
     * Waits until the agent's remote call reached the invoker.
     */
    private void awaitRemoteCall() {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (remote.open.isEmpty() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(remote.open).isNotEmpty();
    }

    private void awaitRemoteCalls(int count) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (remote.open.size() < count && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(remote.open).hasSize(count);
    }

    private static String goalIdOf(Agent agent) {
        return String.valueOf(agent.requests.get(0).getMetadata().get("runtime.goalId"));
    }

    /**
     * The agent as the engine hosts it: with goals only when the test turned them on.
     *
     * @param agent test agent to register
     * @return registration backed by the supplied test agent
     */
    private static GoalAgentRegistration registration(Agent agent) {
        return new GoalAgentRegistration(agent.hasGoals ? agent : null, () -> agent);
    }

    private static com.openjiuwen.service.spec.goal.GoalContext closed(
            com.openjiuwen.service.spec.goal.GoalContext goal) {
        goal.setStatus(GoalStatus.CLOSED);
        goal.setOutcome(com.openjiuwen.service.spec.goal.GoalOutcome.ACHIEVED);
        goal.setCloseReason(com.openjiuwen.service.spec.goal.GoalCloseReason.COMPLETED);
        return goal;
    }

    /** An agent whose behavior the tests set. */
    private static final class Agent implements AgentHandler, GoalInputClassifier, AutoCloseable {
        private final List<ServeRequest> requests = new CopyOnWriteArrayList<>();
        private final List<InputContext> decisions = new CopyOnWriteArrayList<>();
        private final List<String> released = new CopyOnWriteArrayList<>();
        private volatile boolean hasGoals;
        private volatile boolean shouldCloseOnFirstRun;
        private volatile boolean isRemoteOnFirstRun;
        private volatile List<RemoteCallRequest> remoteCalls = List.of(new RemoteCallRequest("call-1", "travel",
                Map.of()));
        private volatile Function<ServeRequest, Object> interrupt = request -> null;
        private volatile Function<ServeRequest, String> answer = request -> "done";
        private volatile Function<InputContext, InputDecision> decision = context -> InputDecision.newGoal();
        private java.util.function.Consumer<QueryStreamObserver> onRun = observer -> { };
        private volatile Runnable blocked = () -> {
        };
        private volatile GoalService goalService;

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            requests.add(request);
            onRun.accept(observer);
            blocked.run();
            Object pending = interrupt.apply(request);
            if (pending != null) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, pending));
            }
            if (requests.size() == 1 && isRemoteOnFirstRun) {
                // The agent hands each call to the engine as an interrupt, as Core reports it.
                for (RemoteCallRequest call : remoteCalls) {
                    Map<String, Object> context = new java.util.LinkedHashMap<>();
                    context.put(RemoteCallRequest.INTERRUPT_KIND_KEY, RemoteCallRequest.REMOTE_CALL_KIND);
                    context.put("agentName", call.capability());
                    Map<String, Object> remoteInterrupt = new java.util.LinkedHashMap<>();
                    remoteInterrupt.put("context", context);
                    remoteInterrupt.put("toolCallId", call.toolCallId());
                    remoteInterrupt.put("toolName", "delegate");
                    remoteInterrupt.put("message", ((Map<?, ?>) call.request()).get("message"));
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteInterrupt));
                }
                return;
            }
            if (shouldCloseOnFirstRun) {
                closeGoal(request);
            }
            String reply = answer.apply(request);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, reply));
            observer.onComplete(new QueryResponse(reply, request.getConversationId()));
        }

        private void closeGoal(ServeRequest request) {
            String goalId = String.valueOf(request.getMetadata().get("runtime.goalId"));
            com.openjiuwen.service.spec.goal.GoalContext goal = goalService.read(goalId);
            goal.setStatus(GoalStatus.CLOSED);
            goal.setOutcome(com.openjiuwen.service.spec.goal.GoalOutcome.ACHIEVED);
            goal.setCloseReason(com.openjiuwen.service.spec.goal.GoalCloseReason.COMPLETED);
            goalService.commit(goal);
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException("the engine streams");
        }

        @Override
        public void close() {
            released.add(String.valueOf(requests.get(requests.size() - 1).getMetadata().get("runtime.goalId")));
        }

        @Override
        public InputDecision classify(InputContext context) {
            decisions.add(context);
            return decision.apply(context);
        }
    }

    /** A remote invoker that answers only what the test hands in. */
    private static final class Remote implements RemoteInvoker {
        private final List<String> cancelled = new CopyOnWriteArrayList<>();
        private final List<Object> answers = new CopyOnWriteArrayList<>();
        private final List<String> open = new CopyOnWriteArrayList<>();
        private volatile RemoteResultSink sink;
        private volatile int next;

        @Override
        public void bind(RemoteResultSink resultSink) {
            sink = resultSink;
        }

        @Override
        public Mono<RemoteResult> invoke(RemoteCall call) {
            open.add(call.operationId());
            int index = next++;
            return answers.size() > index ? Mono.just(assertInstanceOf(RemoteResult.class, answers.get(index)))
                    : Mono.never();
        }

        @Override
        public Mono<RemoteResult> reply(String operationId, Object answer) {
            answers.add(answer);
            return Mono.just(new RemoteResult(operationId, RemoteOutcome.COMPLETED, "booked", null));
        }

        @Override
        public Mono<Void> cancel(String operationId) {
            cancelled.add(operationId);
            return Mono.empty();
        }
    }
}
