/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.InputDecisionException;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RemoteCall;
import com.openjiuwen.service.spec.engine.RemoteCallRequest;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RemoteOutcome;
import com.openjiuwen.service.spec.engine.RemoteResult;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.engine.WaitReason;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.RemoteResultSink;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.engine.GoalInputClassifier;
import com.openjiuwen.service.spec.engine.GoalSessionIds;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Unit tests for {@link DefaultRuntimeEngine}.
 *
 * @since 0.1.6
 */
class DefaultRuntimeEngineTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final TrustedSubject USER = new TrustedSubject("tenant-1", "user-1", "space-1");

    private final ScriptHandler handler = new ScriptHandler();

    private final GoalService goals = new InMemoryGoalService();

    private DefaultRuntimeEngine engine;

    @BeforeEach
    void setUp() {
        engine = new DefaultRuntimeEngine(agentId -> "agent-1".equals(agentId) ? registration() : null, null, goals);
    }

    @AfterEach
    void tearDown() {
        engine.close();
    }

    private static InboundMessage userInput(String messageId, String text) {
        return InboundMessage.userInput("agent-1", "session-1", messageId, USER, List.of(ContentPart.text(text)));
    }

    private static InboundMessage answerTo(String goalId, String messageId, String text) {
        return new InboundMessage("agent-1", "session-1", messageId, USER, List.of(ContentPart.text(text)),
                Target.goal(goalId), Trigger.USER_INPUT, Map.of());
    }

    private List<OutputEvent> runTurn(InboundMessage message) {
        List<OutputEvent> events = engine.stream(message).collectList().block(TIMEOUT);
        assertThat(events).as("events of the turn").isNotNull();
        return events;
    }

    /** Waits until the agent was called the given number of times, then returns the retained events. */
    private List<OutputEvent> retainedAfter(int agentCalls) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (handler.requests.size() < agentCalls && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(handler.requests).hasSize(agentCalls);
        String goalId = String.valueOf(handler.requests.get(0).getMetadata().get(Requests.KEY_GOAL_ID));
        List<OutputEvent> events = engine.subscribe(SubscriptionRequest.goal(goalId))
                .takeUntil(DefaultRuntimeEngineTest::isRunEnd).collectList().block(TIMEOUT);
        assertThat(events).as("retained events").isNotNull();
        return events;
    }

    private List<OutputEvent> lifeOf(String goalId) {
        List<OutputEvent> events = engine.subscribe(SubscriptionRequest.goal(goalId)).collectList().block(TIMEOUT);
        assertThat(events).as("retained events of the goal").isNotNull();
        return events;
    }

    /** Whether an event reports that a run ended. */
    private static boolean isRunEnd(OutputEvent event) {
        return event.type() == EventType.RUN_STATE && event.payload() instanceof RunState state && state.isFinal();
    }

    private static RunState lastRunState(List<OutputEvent> events) {
        return events.stream().filter(DefaultRuntimeEngineTest::isRunEnd).map(event -> (RunState) event.payload())
                .reduce((first, second) -> second).orElseThrow();
    }

    private static Map<String, Object> confirmInterrupt() {
        return Map.of("type", "__interaction__", "message", "Confirm?", "context", Map.of("_interrupt_kind", "confirm"),
                "toolCallId", "call-1", "toolName", "confirm");
    }

    /** The handler as the engine hosts it: with goals only when the test turned them on. */
    private GoalAgentRegistration registration() {
        return new GoalAgentRegistration(handler.withGoals ? handler : null, () -> handler);
    }

    private static RemoteCallRequest ticketCall() {
        return new RemoteCallRequest("call-1", "ticket-agent", Map.of("toolName", "delegate", "message",
                "book the ticket"));
    }

    /** A handler whose behavior is a function of the request it receives. */
    private static final class ScriptHandler implements AgentHandler, GoalInputClassifier, AutoCloseable {
        private final List<ServeRequest> requests = new CopyOnWriteArrayList<>();
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger starts = new AtomicInteger();
        private final List<String> released = new CopyOnWriteArrayList<>();
        private final List<InputContext> decisions = new CopyOnWriteArrayList<>();
        private Function<ServeRequest, String> answer = request -> "done";
        private Function<ServeRequest, ?> interrupt = request -> null;
        private boolean asksRemoteOnFirstCall;
        private Function<InputContext, InputDecision> decision = context -> InputDecision.newGoal();
        private GoalService goals;
        private boolean withGoals;

        @Override
        public void start() {
            starts.incrementAndGet();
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
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            requests.add(request);
            calls.incrementAndGet();
            if (asksRemoteOnFirstCall && calls.get() == 1) {
                // The agent hands the call to the engine as an interrupt, as Core reports it.
                RemoteCallRequest call = ticketCall();
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("context",
                        Map.of(RemoteCallRequest.INTERRUPT_KIND_KEY, RemoteCallRequest.REMOTE_CALL_KIND, "agentName",
                                call.capability()), "toolCallId", call.toolCallId(), "toolName", "delegate")));
                return;
            }
            Object pending = interrupt.apply(request);
            if (pending != null) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, pending));
            }
            String reply = answer.apply(request);
            if (reply != null) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, reply));
            }
            observer.onComplete(new QueryResponse(reply, request.getConversationId()));
        }

        @Override
        public InputDecision classify(InputContext context) {
            decisions.add(context);
            return decision.apply(context);
        }
    }

    @Nested
    @DisplayName("goals and runs")
    class GoalsAndRuns {

        @Test
        void stream_agentWithGoals_createsGoalFromInputAndEndsWithResult() {
            // Given
            handler.withGoals = true;
            handler.answer = request -> "flight found";

            // When
            List<OutputEvent> events = runTurn(userInput("m1", "find a flight"));

            // Then
            GoalContext goal = goals.read(events.get(0).goalId());
            assertThat(goal.getDescription()).isEqualTo("find a flight");
            assertThat(goal.getSessionId()).isEqualTo("session-1");
            assertThat(goal.getUserId()).isEqualTo("user-1");
            assertThat(events).extracting(OutputEvent::type).contains(EventType.MESSAGE, EventType.RESULT);
            assertThat(lastRunState(events)).isEqualTo(RunState.ENDED);
            assertThat(handler.starts).hasValue(1);
        }

        @Test
        void stream_agentWithoutGoals_runsOnceWithoutGoal() {
            // Given
            handler.answer = request -> "hello";

            // When
            Receipt receipt = engine.submit(userInput("m1", "hi")).block(TIMEOUT);
            List<OutputEvent> events = engine.subscribe(SubscriptionRequest.run(receipt.runId())).collectList()
                    .block(TIMEOUT);

            // Then
            assertThat(receipt.goalId()).isNull();
            assertThat(receipt.runId()).isNotBlank();
            assertThat(events).extracting(OutputEvent::type).contains(EventType.RESULT);
            assertThat(events).allMatch(event -> event.goalId() == null);
            assertThat(goals.query(new com.openjiuwen.service.spec.goal.GoalQuery(null, null, null, List.of(), null,
                    null))).isEmpty();
        }

        @Test
        void submit_unknownAgent_rejected() {
            // Given
            InboundMessage input = InboundMessage.userInput("agent-x", "session-1", "m1", USER, List.of());

            // When
            Receipt receipt = engine.submit(input).block(TIMEOUT);

            // Then
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.REJECTED);
            assertThat(receipt.reason()).contains("agent not hosted");
        }

        @Test
        void submit_sameMessageTwice_agentRunsOnce() {
            // Given
            Receipt first = engine.submit(userInput("m1", "hello")).block(TIMEOUT);
            engine.subscribe(SubscriptionRequest.run(first.runId())).collectList().block(TIMEOUT);

            // When
            Receipt second = engine.submit(userInput("m1", "hello")).block(TIMEOUT);

            // Then
            assertThat(second.status()).isEqualTo(ReceiptStatus.ACCEPTED);
            assertThat(second.runId()).isEqualTo(first.runId());
            assertThat(handler.requests).hasSize(1);
        }

        @Test
        void request_metadata_carriesGoalAndRun() {
            // Given
            handler.withGoals = true;
            List<OutputEvent> events = runTurn(userInput("m1", "hello"));

            // When + Then
            Map<String, Object> metadata = handler.requests.get(0).getMetadata();
            assertThat(metadata).containsEntry(Requests.KEY_GOAL_ID, events.get(0).goalId())
                    .containsEntry(Requests.KEY_TRIGGER, "USER_INPUT").containsKey(Requests.KEY_RUN_ID);
            assertThat(handler.requests.get(0).getConversationId())
                    .isEqualTo(GoalSessionIds.ofGoal("session-1", events.get(0).goalId()));
        }
    }

    @Nested
    @DisplayName("input attribution")
    class InputAttribution {

        @Test
        void stream_agentDecidesToContinueGoal_answerReachesThatGoal() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> handler.calls.get() == 1 ? confirmInterrupt() : null;
            List<OutputEvent> first = runTurn(userInput("m1", "book a hotel"));
            String goalId = first.get(0).goalId();
            handler.decision = context -> InputDecision.continueGoal(context.openGoals().get(0).goal().goalId());

            // When
            List<OutputEvent> second = runTurn(userInput("m2", "yes"));

            // Then
            assertThat(second.get(0).goalId()).isEqualTo(goalId);
            assertThat(lastRunState(second)).isEqualTo(RunState.ENDED);
            assertThat(handler.starts).hasValue(1);
        }

        @Test
        void decideInput_receivesHistoryAndOpenGoals() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> confirmInterrupt();
            runTurn(userInput("m1", "book a hotel"));
            handler.decision = context -> {
                // Then (asserted inside the decision, which sees what the engine passes)
                assertThat(context.history()).extracting(entry -> entry.text()).contains("book a hotel", "Confirm?");
                assertThat(context.openGoals()).hasSize(1);
                return InputDecision.newGoal();
            };

            // When
            runTurn(userInput("m2", "also find a meeting room"));

            // Then
            assertThat(engine.goals(GoalExecutionQuery.ofSession("session-1")).collectList().block(TIMEOUT))
                    .hasSize(2);
        }

        @Test
        void stream_agentStartsSecondGoalWhileFirstWaits_runsInParallelSlots() {
            // Given
            handler.withGoals = true;
            engine.close();
            engine = new DefaultRuntimeEngine(agentId -> registration(), null, goals, 64, java.time.Clock.systemUTC(), 1);
            handler.interrupt = request -> handler.calls.get() == 1 ? confirmInterrupt() : null;
            List<OutputEvent> first = runTurn(userInput("m1", "book a hotel"));

            // When
            List<OutputEvent> second = runTurn(userInput("m2", "find a flight"));

            // Then
            assertThat(second.get(0).goalId()).isNotEqualTo(first.get(0).goalId());
            assertThat(lastRunState(second)).isEqualTo(RunState.ENDED);
            assertThat(handler.starts).hasValue(2);
        }

        @Test
        void submit_addressedGoalOfAnotherUser_rejected() {
            // Given
            handler.withGoals = true;
            String goalId = runTurn(userInput("m1", "hello")).get(0).goalId();
            TrustedSubject other = new TrustedSubject("tenant-1", "user-2", "space-1");
            InboundMessage input = new InboundMessage("agent-1", "session-1", "m2", other, List.of(), Target.goal(goalId),
                    Trigger.USER_INPUT, Map.of());

            // When
            Receipt receipt = engine.submit(input).block(TIMEOUT);

            // Then
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.REJECTED);
            assertThat(receipt.reason()).contains("another session or user");
        }
    }

    @Nested
    @DisplayName("waiting, closing and control")
    class WaitingClosingAndControl {

        @Test
        void stream_agentAsksUser_goalWaitsThenEndsOnAnswer() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> handler.calls.get() == 1 ? confirmInterrupt() : null;
            List<OutputEvent> first = runTurn(userInput("m1", "book a hotel"));
            String goalId = first.get(0).goalId();

            // When
            List<OutputEvent> second = runTurn(answerTo(goalId, "m2", "yes"));

            // Then
            assertThat(first).extracting(OutputEvent::type).contains(EventType.INTERACTION_REQUIRED);
            assertThat(lastRunState(first)).isEqualTo(RunState.ENDED);
            assertThat(engine.goal(goalId).block(TIMEOUT).waitingFor()).isNull();
        }

        @Test
        void goal_waitingForUser_reportsWaitReason() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> confirmInterrupt();
            String goalId = runTurn(userInput("m1", "book a hotel")).get(0).goalId();

            // When
            var view = engine.goal(goalId).block(TIMEOUT);

            // Then
            assertThat(view.waitingFor()).isEqualTo(WaitReason.USER_INPUT);
            assertThat(view.isRunning()).isFalse();
        }

        @Test
        void run_agentClosesGoal_instanceIsReleasedAndEventsComplete() {
            // Given
            handler.withGoals = true;
            handler.goals = goals;
            handler.answer = request -> {
                GoalContext goal = goals.read(String.valueOf(request.getMetadata().get(Requests.KEY_GOAL_ID)));
                goal.setStatus(GoalStatus.CLOSED);
                goal.setOutcome(GoalOutcome.ACHIEVED);
                goal.setCloseReason(GoalCloseReason.COMPLETED);
                goals.commit(goal);
                return "booked";
            };

            // When
            List<OutputEvent> events = runTurn(userInput("m1", "book a hotel"));

            // Then
            String goalId = events.get(0).goalId();
            assertThat(handler.released).containsExactly(goalId);
            assertThat(lifeOf(goalId)).extracting(OutputEvent::type).contains(EventType.RESULT);
        }

        @Test
        void control_cancelGoal_agentReceivesControlInput() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> confirmInterrupt();
            String goalId = runTurn(userInput("m1", "book a hotel")).get(0).goalId();
            handler.interrupt = request -> null;
            ControlCommand command = new ControlCommand("agent-1", "session-1", Target.goal(goalId),
                    ControlAction.CANCEL_GOAL, USER);

            // When
            Receipt receipt = engine.control(command).block(TIMEOUT);
            List<OutputEvent> events = retainedAfter(2);

            // Then
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.ACCEPTED);
            assertThat(String.valueOf(handler.requests.get(1).getMetadata().get(Requests.KEY_CONTROL)))
                    .isEqualTo("CANCEL_GOAL");
            assertThat(events).isNotEmpty();
        }

        @Test
        void control_cancelRunOfIdleGoal_isAcceptedAndGoalStaysOpen() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> confirmInterrupt();
            String goalId = runTurn(userInput("m1", "book a hotel")).get(0).goalId();

            // When
            Receipt receipt = engine.control(new ControlCommand("agent-1", "session-1", Target.goal(goalId),
                    ControlAction.CANCEL_RUN, USER)).block(TIMEOUT);

            // Then
            assertThat(receipt.status()).isEqualTo(ReceiptStatus.ACCEPTED);
            assertThat(engine.goal(goalId).block(TIMEOUT).waitingFor()).isEqualTo(WaitReason.USER_INPUT);
        }
    }

    @Nested
    @DisplayName("remote calls")
    class RemoteCalls {

        /** Answers every remote call with a fixed result. */
        /** A remote capability that accepts a call and delivers its result when the test says so. */
        private final class LateRemote implements RemoteInvoker {
            private final List<RemoteCall> calls = new CopyOnWriteArrayList<>();

            private RemoteResultSink sink;

            @Override
            public Mono<RemoteResult> invoke(RemoteCall call) {
                calls.add(call);
                return Mono.just(new RemoteResult(call.operationId(), RemoteOutcome.ACCEPTED, null, null));
            }

            @Override
            public Mono<RemoteResult> reply(String operationId, Object answer) {
                return Mono.just(new RemoteResult(operationId, RemoteOutcome.COMPLETED, "answered", null));
            }

            @Override
            public Mono<Void> cancel(String operationId) {
                return Mono.empty();
            }

            @Override
            public void bind(RemoteResultSink results) {
                sink = results;
            }

            boolean deliver(RemoteResult result) {
                return sink.accept(result);
            }
        }

        private final class FixedRemote implements RemoteInvoker {
            private final List<RemoteCall> calls = new CopyOnWriteArrayList<>();

            @Override
            public Mono<RemoteResult> invoke(RemoteCall call) {
                calls.add(call);
                return Mono.just(new RemoteResult(call.operationId(), RemoteOutcome.COMPLETED, "ticket-ok", null,
                        Map.of("leadOut", "hotel")));
            }

            @Override
            public Mono<RemoteResult> reply(String operationId, Object answer) {
                return Mono.just(new RemoteResult(operationId, RemoteOutcome.COMPLETED, "answered", null));
            }

            @Override
            public Mono<Void> cancel(String operationId) {
                return Mono.empty();
            }
        }

        @Test
        void run_agentDelegates_resultWakesGoal() {
            // Given
            FixedRemote remote = new FixedRemote();
            engine.close();
            engine = new DefaultRuntimeEngine(agentId -> registration(), remote, goals);
            handler.withGoals = true;
            handler.asksRemoteOnFirstCall = true;
            Receipt receipt = engine.submit(userInput("m1", "book a flight")).block(TIMEOUT);

            // When
            List<OutputEvent> events = retainedAfter(2);

            // Then
            assertThat(remote.calls).hasSize(1);
            assertThat(remote.calls.get(0).capability()).isEqualTo("ticket-agent");
            assertThat(handler.requests).hasSize(2);
            assertThat(handler.requests.get(1).getMetadata().get(Requests.KEY_REMOTE_RESULTS))
                    .isEqualTo(Map.of("call-1", "ticket-ok"));
            assertThat(handler.requests.get(1).getRemoteResponseMetadata())
                    .isEqualTo(Map.of("call-1", Map.of("leadOut", "hotel")));
            assertThat(lastRunState(events)).isEqualTo(RunState.ENDED);
        }

        @Test
        void run_goalPausedWhileARemoteResultIsPending_lateResultDoesNotTakeItUpAgain() {
            // Given: a goal that waits for the result of a remote call.
            LateRemote remote = new LateRemote();
            engine.close();
            engine = new DefaultRuntimeEngine(agentId -> registration(), remote, goals);
            handler.withGoals = true;
            handler.asksRemoteOnFirstCall = true;
            handler.goals = goals;
            engine.submit(userInput("m1", "book a flight")).block(TIMEOUT);
            String goalId = goals.query(new GoalQuery("agent-1", "session-1", null, List.of(), null, null)).get(0)
                    .goalId();
            waitUntil(() -> handler.requests.size() == 1 && remote.calls.size() == 1);

            // When: the user pauses the goal, and the result of the call arrives late.
            engine.control(new ControlCommand("agent-1", "session-1", Target.goal(goalId), ControlAction.PAUSE_GOAL,
                    USER)).block(TIMEOUT);
            // ... and the run that paused the goal has ended.
            waitUntil(() -> goals.read(goalId).getStatus() == GoalStatus.SUSPENDED
                    && !engine.goal(goalId).block(TIMEOUT).isRunning());
            assertThat(goals.read(goalId).getSuspendReason()).isEqualTo(GoalSuspendReason.USER_PAUSED);
            assertThat(goals.read(goalId).getResumeInfo().operationId()).isEqualTo(remote.calls.get(0).operationId());
            boolean waited = remote.deliver(new RemoteResult(remote.calls.get(0).operationId(), RemoteOutcome.COMPLETED,
                    "late ticket", null, Map.of("leadOut", "hotel")));
            // A paused goal still owns the operation. Receipt never implies automatic execution.
            assertThat(waited).isTrue();
            waitUntil(() -> {
                var view = engine.goal(goalId).block(TIMEOUT);
                return !view.isRunning() && !view.hasPendingInput();
            });
            assertThat(handler.requests).hasSize(1);
            assertThat(goals.read(goalId).getStatus()).isEqualTo(GoalStatus.SUSPENDED);
            List<OutputEvent> query = runTurn(answerTo(goalId, "progress", "现在进展如何？"));
            assertThat(query).extracting(OutputEvent::type).contains(EventType.RESULT);
            assertThat(goals.read(goalId).getStatus()).isEqualTo(GoalStatus.SUSPENDED);
            assertThat(handler.requests).hasSize(1);
            runTurn(answerTo(goalId, "resume", "continue"));
            assertThat(remote.calls).hasSize(1);
            assertThat(handler.requests).hasSize(2);
            assertThat(handler.requests.get(1).getMetadata().get(Requests.KEY_REMOTE_RESULTS).toString())
                    .contains("late ticket");
            assertThat(handler.requests.get(1).getRemoteResponseMetadata())
                    .isEqualTo(Map.of("call-1", Map.of("leadOut", "hotel")));
            assertThat(handler.requests.get(1).lastUserQuery()).isEqualTo("book a flight");
        }

        @Test
        void callbacksInReverseOrderKeepMetadataWithEachToolCallAndOutOfText() {
            LateRemote remote = new LateRemote();
            engine.close();
            engine = new DefaultRuntimeEngine(agentId -> registration(), remote, goals);
            handler.withGoals = true;
            handler.interrupt = request -> handler.calls.get() == 1
                    ? List.of(delegation("call-1"), delegation("call-2")) : null;

            engine.submit(userInput("two", "book")).block(TIMEOUT);
            waitUntil(() -> remote.calls.size() == 2);
            assertThat(remote.deliver(new RemoteResult(remote.calls.get(1).operationId(), RemoteOutcome.COMPLETED,
                    "second", null, Map.of("leadOut", "taxi")))).isTrue();
            assertThat(remote.deliver(new RemoteResult(remote.calls.get(0).operationId(), RemoteOutcome.COMPLETED,
                    "first", null, Map.of("leadOut", "hotel")))).isTrue();
            waitUntil(() -> handler.requests.size() == 2);

            ServeRequest resumed = handler.requests.get(1);
            assertThat(resumed.getRemoteResponseMetadata()).isEqualTo(Map.of(
                    "call-1", Map.of("leadOut", "hotel"), "call-2", Map.of("leadOut", "taxi")));
            assertThat(resumed.getMetadata().get(Requests.KEY_REMOTE_RESULTS))
                    .isEqualTo(Map.of("call-1", "first", "call-2", "second"));
            assertThat(resumed.getMetadata().toString()).doesNotContain("leadOut", "taxi", "hotel");
        }

        private Map<String, Object> delegation(String id) {
            return Map.of("context", Map.of(RemoteCallRequest.INTERRUPT_KIND_KEY,
                    RemoteCallRequest.REMOTE_CALL_KIND, "agentName", "ticket-agent"),
                    "toolCallId", id, "toolName", "delegate");
        }

        @Test
        void resumeBeforeReceiptWaitsForTheOriginalOperation() {
            LateRemote remote = new LateRemote();
            engine.close();
            engine = new DefaultRuntimeEngine(agentId -> registration(), remote, goals);
            handler.withGoals = true;
            handler.asksRemoteOnFirstCall = true;
            String id = engine.submit(userInput("ticket", "flight")).block(TIMEOUT).goalId();
            waitUntil(() -> remote.calls.size() == 1 && !engine.goal(id).block(TIMEOUT).isRunning());
            engine.control(new ControlCommand("agent-1", "session-1", Target.goal(id), ControlAction.PAUSE_GOAL,
                    USER)).block(TIMEOUT);
            waitUntil(() -> goals.read(id).getStatus() == GoalStatus.SUSPENDED);
            engine.control(new ControlCommand("agent-1", "session-1", Target.goal(id), ControlAction.RESUME_GOAL,
                    USER)).block(TIMEOUT);
            waitUntil(() -> goals.read(id).getStatus() == GoalStatus.WAITING);
            assertThat(handler.requests).hasSize(1);
            assertThat(remote.calls).hasSize(1);
            assertThat(remote.deliver(new RemoteResult(remote.calls.get(0).operationId(),
                    RemoteOutcome.COMPLETED, "F1", null))).isTrue();
            waitUntil(() -> handler.requests.size() == 2);
            assertThat(handler.requests.get(1).getMetadata().get(Requests.KEY_REMOTE_RESULTS).toString())
                    .contains("F1");
        }

        private void waitUntil(java.util.function.BooleanSupplier condition) {
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(condition.getAsBoolean()).as("the engine reached the expected state").isTrue();
        }

        @Test
        void run_remoteCallsNotSupported_failureIsHandedToAgent() {
            // Given
            handler.withGoals = true;
            handler.asksRemoteOnFirstCall = true;
            engine.submit(userInput("m1", "book a flight")).block(TIMEOUT);

            // When
            retainedAfter(2);

            // Then
            assertThat(handler.requests).hasSize(2);
            assertThat(String.valueOf(handler.requests.get(1).getMetadata().get(Requests.KEY_REMOTE_RESULTS)))
                    .contains("not supported");
        }
    }

    @Nested
    @DisplayName("goal events, clarification and described goals")
    class GoalEvents {

        private GoalStateChange state(OutputEvent event) {
            return (GoalStateChange) event.payload();
        }

        @Test
        void stream_newGoal_emitsCreatedThenClosed() {
            // Given
            handler.withGoals = true;
            handler.goals = goals;
            handler.answer = request -> {
                GoalContext goal = goals.read(String.valueOf(request.getMetadata().get(Requests.KEY_GOAL_ID)));
                goal.setStatus(GoalStatus.CLOSED);
                goal.setOutcome(GoalOutcome.PARTIAL);
                goal.setCloseReason(GoalCloseReason.COMPLETED);
                goal.setConclusionDescription("the flight was booked, the hotel was not");
                goals.commit(goal);
                return "done";
            };

            // When
            List<OutputEvent> events = runTurn(userInput("m1", "book a flight and a hotel"));

            // Then
            List<OutputEvent> states = events.stream().filter(event -> event.type() == EventType.GOAL_STATE)
                    .toList();
            assertThat(states).extracting(event -> state(event).kind()).containsExactly(GoalStateChange.Kind.CREATED,
                    GoalStateChange.Kind.CLOSED);
            assertThat(state(states.get(0)).description()).isEqualTo("book a flight and a hotel");
            GoalStateChange closed = state(states.get(1));
            assertThat(closed.outcome()).isEqualTo(GoalOutcome.PARTIAL);
            assertThat(closed.closeReason()).isEqualTo(GoalCloseReason.COMPLETED);
            assertThat(closed.conclusion()).isEqualTo("the flight was booked, the hotel was not");
            assertThat(events.get(0).goalId()).isEqualTo(closed.goalId());
        }

        @Test
        void stream_agentAsksUser_goalWaitsThenResumesWithEvents() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> handler.calls.get() == 1 ? confirmInterrupt() : null;
            List<OutputEvent> first = runTurn(userInput("m1", "book a hotel"));
            String goalId = first.get(0).goalId();

            // When
            List<OutputEvent> second = runTurn(answerTo(goalId, "m2", "yes"));

            // Then
            List<OutputEvent> states = first.stream().filter(event -> event.type() == EventType.GOAL_STATE)
                    .toList();
            assertThat(states).extracting(event -> state(event).kind()).containsExactly(GoalStateChange.Kind.CREATED,
                    GoalStateChange.Kind.WAITING);
            assertThat(state(states.get(1)).waitReason())
                    .isEqualTo(com.openjiuwen.service.spec.goal.GoalWaitReason.USER_INPUT);
            // The goal service knows the same state as the engine.
            assertThat(goals.read(goalId).getStatus()).isEqualTo(GoalStatus.ACTIVE);
            assertThat(second.stream().filter(event -> event.type() == EventType.GOAL_STATE).map(this::state)
                    .map(GoalStateChange::kind)).contains(GoalStateChange.Kind.RESUMED);
        }

        @Test
        void decideInput_receivesTheQuestionTheGoalAsks() {
            // Given
            handler.withGoals = true;
            handler.interrupt = request -> confirmInterrupt();
            runTurn(userInput("m1", "book a hotel"));
            handler.decision = context -> {
                assertThat(context.openGoals().get(0).pendingQuestion()).isEqualTo("Confirm?");
                return InputDecision.continueGoal(context.openGoals().get(0).goal().goalId());
            };

            // When
            runTurn(userInput("m2", "yes"));

            // Then: the assertion inside the decision ran.
            assertThat(handler.decisions).hasSize(2);
        }

        @Test
        void stream_agentPutsGoalAside_emitsSuspended() {
            // Given
            handler.withGoals = true;
            handler.goals = goals;
            handler.interrupt = request -> handler.calls.get() == 1 ? confirmInterrupt() : null;
            List<OutputEvent> first = runTurn(userInput("m1", "book a hotel"));
            String goalId = first.get(0).goalId();
            handler.interrupt = request -> null;
            handler.answer = request -> {
                GoalContext goal = goals.read(goalId);
                goal.setStatus(GoalStatus.ACTIVE);
                goals.commit(goal);
                goal.setStatus(GoalStatus.SUSPENDED);
                goal.setSuspendReason(com.openjiuwen.service.spec.goal.GoalSuspendReason.USER_PAUSED);
                goals.commit(goal);
                return "paused";
            };

            // When
            List<OutputEvent> second = runTurn(answerTo(goalId, "m2", "pause"));

            // Then
            assertThat(second.stream().filter(event -> event.type() == EventType.GOAL_STATE).map(this::state)
                    .map(GoalStateChange::kind)).containsSubsequence(GoalStateChange.Kind.RESUMED,
                            GoalStateChange.Kind.SUSPENDED);
            assertThat(goals.read(goalId).getSuspendReason())
                    .isEqualTo(com.openjiuwen.service.spec.goal.GoalSuspendReason.USER_PAUSED);
        }

        @Test
        void stream_agentAsksWhichGoal_emitsClarificationAndStartsNoGoal() {
            // Given
            handler.withGoals = true;
            String goalId = runTurn(userInput("m1", "book a hotel")).get(0).goalId();
            handler.decision = context -> InputDecision.clarify(new Clarification("Which one do you mean?",
                    List.of(new Clarification.Choice(goalId, "book a hotel"))));

            // When
            List<OutputEvent> events = runTurn(userInput("m2", "yes, that one"));

            // Then
            assertThat(events).hasSize(1);
            assertThat(events.get(0).type()).isEqualTo(EventType.CLARIFICATION_REQUIRED);
            assertThat(events.get(0).goalId()).isNull();
            assertThat(engine.goals(GoalExecutionQuery.ofSession("session-1")).collectList().block(TIMEOUT))
                    .hasSize(1);
            assertThat(handler.requests).hasSize(1);
        }

        @Test
        void stream_agentCannotPlaceInput_inputIsRejected() {
            // Given
            handler.withGoals = true;
            handler.decision = context -> {
                throw new InputDecisionException(
                        RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, "the model did not answer"));
            };

            // When + Then
            StepVerifier.create(engine.stream(userInput("m1", "hello"))).expectErrorSatisfies(error -> {
                assertThat(error).isInstanceOf(EngineRequestException.class);
                assertThat(error.getMessage()).contains("the model did not answer");
            }).verify(TIMEOUT);
            assertThat(handler.requests).isEmpty();
        }

        @Test
        void stream_agentDescribesNewGoal_goalUsesTheDescription() {
            // Given
            handler.withGoals = true;
            handler.decision = context -> InputDecision.newGoal("预订上海的酒店");

            // When
            runTurn(userInput("m1", "帮我在上海找个住的地方"));

            // Then
            assertThat(goals.query(new com.openjiuwen.service.spec.goal.GoalQuery(null, "session-1", null, List.of(),
                    null, null))).extracting(com.openjiuwen.service.spec.goal.GoalSummary::description).containsExactly("预订上海的酒店");
        }
    }
}
