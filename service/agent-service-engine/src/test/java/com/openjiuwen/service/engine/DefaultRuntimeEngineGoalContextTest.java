/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.SessionContext;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for what the runtime engine keeps about a session, and for the handler of a goal.
 *
 * @since 0.1.6
 */
class DefaultRuntimeEngineGoalContextTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final TrustedSubject USER = new TrustedSubject("tenant-1", "user-1", "space-1");

    private final GoalService goals = new InMemoryGoalService();

    private final List<Handler> handlers = new CopyOnWriteArrayList<>();

    private DefaultRuntimeEngine engine;

    @AfterEach
    void tearDown() {
        engine.close();
    }

    private void start() {
        engine = new DefaultRuntimeEngine(agentId -> new GoalAgentRegistration(context -> InputDecision.newGoal(),
                () -> {
                    Handler handler = new Handler(goals);
                    handlers.add(handler);
                    return handler;
                }), null, goals);
    }

    private static InboundMessage userInput(String messageId, String text) {
        return InboundMessage.userInput("agent-1", "session-1", messageId, USER, List.of(ContentPart.text(text)));
    }

    private String runTurn(String messageId, String text) {
        List<OutputEvent> events = engine.stream(userInput(messageId, text)).collectList().block(TIMEOUT);
        assertThat(events).as("events of the turn").isNotNull();
        assertThat(events.get(0).goalId()).as("goal of the turn").isNotNull();
        return events.get(0).goalId();
    }

    @Test
    void turn_inputAnswerAndGoalAreSharedByTheSession() {
        // Given
        start();

        // When
        String goalId = runTurn("m1", "book a hotel");

        // Then
        SessionContext shared = goals.readSharedContext(goalId);
        assertThat(shared.inputs()).hasSize(1);
        assertThat(shared.inputs().get(0).text()).isEqualTo("book a hotel");
        assertThat(shared.inputs().get(0).goalId()).isEqualTo(goalId);
        assertThat(shared.history()).extracting(SessionContext.Message::text).containsExactly("book a hotel", "done");
        assertThat(shared.history().get(1).fromUser()).isFalse();
        assertThat(shared.goals()).hasSize(1);
        SessionContext.SessionGoal goal = shared.goals().get(0);
        assertThat(goal.goalId()).isEqualTo(goalId);
        assertThat(goal.inputText()).isEqualTo("book a hotel");
        assertThat(goal.description()).isEqualTo("book a hotel");
        assertThat(goal.status()).isEqualTo("ACTIVE");
    }

    @Test
    void closedGoal_outcomeIsSharedAndItsHandlerIsLetGo() {
        // Given
        start();
        Handler.closesOnRun = true;
        try {
            // When
            String goalId = runTurn("m1", "book a hotel");

            // Then
            SessionContext.SessionGoal goal = goals.readSharedContext(goalId).goals().get(0);
            assertThat(goal.status()).isEqualTo("CLOSED");
            assertThat(goal.outcome()).isEqualTo("ACHIEVED");
            assertThat(handlers).hasSize(1);
            assertThat(handlers.get(0).closed).isTrue();
        } finally {
            Handler.closesOnRun = false;
        }
    }

    @Test
    void goalsOfOneSession_eachHasAHandlerOfItsOwn() {
        // Given
        start();
        Handler.answer = request -> "please confirm";
        Handler.asks = true;
        try {
            runForWhomTheGoalWaits();
        } finally {
            Handler.asks = false;
        }
    }

    private void runForWhomTheGoalWaits() {
        // When
        String first = runTurn("m1", "book a hotel");

        // Then: the goal waits, so its handler stays until the goal closes.
        assertThat(handlers).hasSize(1);
        assertThat(handlers.get(0).closed).isFalse();
        assertThat(goals.read(first).getStatus()).isEqualTo(GoalStatus.WAITING);

        // When: a second goal starts while the first waits for the user.
        String second = runTurn("m2", "find a flight");

        // Then
        assertThat(second).isNotEqualTo(first);
        assertThat(handlers).as("one handler per goal").hasSize(2);
        assertThat(handlers.get(1).requests.get(0).getConversationId())
                .isEqualTo(com.openjiuwen.service.spec.engine.GoalSessionIds.ofGoal("session-1", second));
    }

    @Test
    void closedGoal_whatItKeptForItselfStaysWithTheGoal() {
        // Given
        start();
        String goalId = runTurn("m1", "book a hotel");

        // Then: the data of the goal is separate from what the session shares.
        assertThat(goals.read(goalId).getAgentData()).isEmpty();
        assertThat(goals.readSharedContext(goalId).agentData()).isEmpty();
    }

    /** A handler that answers what the test sets, and knows when it was let go of. */
    private static final class Handler implements AgentHandler, AutoCloseable {

        private static volatile Function<ServeRequest, String> answer = request -> "done";

        private static volatile boolean asks;

        private static volatile boolean closesOnRun;

        private final GoalService goals;

        private final List<ServeRequest> requests = new CopyOnWriteArrayList<>();

        private volatile boolean closed;

        private Handler(GoalService goalService) {
            goals = goalService;
        }

        @Override
        public com.openjiuwen.service.spec.dto.QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException("the engine streams");
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            requests.add(request);
            String reply = answer.apply(request);
            if (asks) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("type", "__interaction__",
                        "message", reply, "toolCallId", "call-1", "toolName", "ask")));
                return;
            }
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, reply));
            if (closesOnRun) {
                GoalContext goal = goals.read(String.valueOf(request.getMetadata().get("runtime.goalId")));
                goal.setStatus(GoalStatus.CLOSED);
                goal.setOutcome(GoalOutcome.ACHIEVED);
                goal.setCloseReason(GoalCloseReason.COMPLETED);
                goals.commit(goal);
            }
            observer.onComplete(new QueryResponse(reply, request.getConversationId()));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void inputWithoutGoal_isSharedWithTheInputOfNoGoal() {
        // Given
        start();
        engine.close();
        engine = new DefaultRuntimeEngine(agentId -> GoalAgentRegistration.withoutGoals(() -> {
            Handler handler = new Handler(goals);
            handlers.add(handler);
            return handler;
        }), null, goals);

        // When
        List<OutputEvent> events = engine.stream(userInput("m1", "hello")).collectList().block(TIMEOUT);

        // Then
        assertThat(events).isNotNull();
        SessionContext shared = goals.readSharedContext(
                USER.sessionKey("agent-1", "session-1"));
        assertThat(shared.inputs()).hasSize(1);
        assertThat(shared.inputs().get(0).goalId()).isNull();
        assertThat(shared.goals()).isEmpty();
        assertThat(handlers).singleElement().satisfies(handler -> assertThat(handler.closed).isTrue());
    }

    @Test
    void input_addressedToAGoal_isRecordedForThatGoal() {
        // Given
        start();
        String goalId = runTurn("m1", "book a hotel");

        // When
        engine.stream(new InboundMessage("agent-1", "session-1", "m2", USER, List.of(ContentPart.text("yes")),
                Target.goal(goalId), Trigger.USER_INPUT, Map.of())).collectList().block(TIMEOUT);

        // Then
        SessionContext shared = goals.readSharedContext(goalId);
        assertThat(shared.inputs()).extracting(SessionContext.Input::goalId).containsExactly(goalId, goalId);
        assertThat(goals.readSharedContext(goalId).goals()).hasSize(1);
    }

    @Test
    void concurrentInputsOfOneSession_nothingIsLostInTheSharedContext() {
        // Given
        start();

        // When: ten inputs of one session are given to the engine at once.
        for (int index = 0; index < 10; index++) {
            engine.submit(userInput("m" + index, "input " + index)).block(TIMEOUT);
        }

        // Then
        List<SessionContext.Input> inputs = goals.readSharedContext(
                USER.sessionKey("agent-1", "session-1")).inputs();
        assertThat(inputs).as("inputs kept for the session").hasSize(10);
    }

    @Test
    void sharedContext_followsTheGoalOwnerAcrossReadsAndWrites() {
        start();
        String first = runTurn("first", "first goal");
        goals.writeSharedContext(first, Map.of("city", "Shanghai"));
        String second = runTurn("second", "second goal");
        SessionContext shared = goals.readSharedContext(second);

        assertThat(shared.agentData()).containsEntry("city", "Shanghai");
        assertThat(shared.history()).extracting(SessionContext.Message::seq).isSorted().doesNotHaveDuplicates();
        assertThat(shared.history().get(0).seq()).isPositive();
        for (TrustedSubject other : List.of(new TrustedSubject("tenant-2", USER.userId(), USER.spaceId()),
                new TrustedSubject(USER.tenantId(), USER.userId(), "space-2"))) {
            SessionContext isolated = goals.readSharedContext(other.sessionKey("agent-1", "session-1"));
            assertThat(isolated.agentData()).isEmpty();
            assertThat(isolated.history()).isEmpty();
            assertThat(isolated.goals()).isEmpty();
        }
    }
}
