/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration;
import com.openjiuwen.service.app.controller.a2a.A2aJsonRpcController;
import com.openjiuwen.service.app.controller.a2a.AgentCardController;
import com.openjiuwen.service.app.engine.RestSubjectResolver;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.engine.DefaultRuntimeEngine;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.WebAsyncTask;

import java.util.List;
import java.util.Map;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The entry point and the operations endpoints follow the settings of the application: they exist
 * when the engine is on, leave when it is off, and use an engine or a protocol adapter of the
 * application.
 *
 * @since 0.1.6
 */
class CustomRestEngineControllerTest {
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RuntimeEngineAutoConfiguration.class))
            .withUserConfiguration(CustomRestEngineController.class, GoalQueryController.class);

    @Test
    void ingressSelectionLeavesOperationsAndOutboundSupportAvailable() {
        runner.withPropertyValues("openjiuwen.service.ingress=legacy-a2a").run(context -> {
            assertThat(context).doesNotHaveBean(CustomRestEngineController.class)
                    .hasSingleBean(GoalQueryController.class);
        });
        runner.withPropertyValues("openjiuwen.service.ingress=custom-rest")
                .withUserConfiguration(A2aJsonRpcController.class, AgentCardController.class)
                .withBean(RestSubjectResolver.class, () -> headers -> SUBJECT)
                .run(context -> assertThat(context).hasSingleBean(CustomRestEngineController.class)
                        .hasSingleBean(RestSubjectResolver.class)
                        .doesNotHaveBean(A2aJsonRpcController.class).doesNotHaveBean(AgentCardController.class));
    }

    @Test
    void contextWithDefaults_registersEntryAndOperations() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(CustomRestEngineController.class).hasSingleBean(GoalQueryController.class)
                    .hasSingleBean(RuntimeEngine.class);
        });
    }

    @Test
    void contextWithEngineSwitchedOff_registersNeitherEntryNorOperations() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RuntimeEngineAutoConfiguration.class))
                .withUserConfiguration(CustomRestEngineController.class, GoalQueryController.class)
                .withPropertyValues("openjiuwen.service.engine.enabled=false").run(context -> {
                    assertThat(context).doesNotHaveBean(RuntimeEngine.class);
                    assertThat(context).doesNotHaveBean(CustomRestEngineController.class);
                    assertThat(context).doesNotHaveBean(GoalQueryController.class);
                });
    }

    @Test
    void contextWithEngineOfTheApplication_usesItAlone() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RuntimeEngineAutoConfiguration.class))
                .withUserConfiguration(CustomRestEngineController.class)
                .withBean(RuntimeEngine.class, ScriptedEngine::new).run(context -> {
                    assertThat(context).hasSingleBean(RuntimeEngine.class);
                    assertThat(context.getBean(RuntimeEngine.class)).isInstanceOf(ScriptedEngine.class);
                    assertThat(context).hasSingleBean(CustomRestEngineController.class);
                });
    }

    @Test
    void contextWithLegacyHandlerPath_leavesThePathToTheLegacyHandler() {
        runner.withPropertyValues("openjiuwen.service.custom-rest.query-path=/v1/{project_id}/agents/{agent_id}"
                + "/conversations/{conversation_id}").run(context -> {
                    assertThat(context).doesNotHaveBean(CustomRestEngineController.class);
                    assertThat(context).hasSingleBean(GoalQueryController.class);
                });
    }

    @Test
    void syncAnswer_keepsFinalChunkAndGoalAcrossTrailingEvents() {
        ScriptedEngine engine = new ScriptedEngine();
        engine.events = List.of(
                new OutputEvent("goal-1", "run-1", null, 1, EventType.RESULT, "draft"),
                new OutputEvent("goal-1", "run-1", null, 2, EventType.MESSAGE,
                        Map.of("payload", Map.of("event", "final_answer_chunk", "content", "confirmed"))),
                new OutputEvent(null, "run-1", null, 3, EventType.RUN_STATE, "ENDED"));
        CustomRestEngineController controller = new CustomRestEngineController(engine,
                new com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter());

        assertThat(answer(controller, "book", Map.of())).contains("confirmed", "goal-1").doesNotContain("draft");
    }

    @Test
    void syncAnswer_ofAQuestion_isTheQuestionOfTheAgent() {
        ScriptedEngine engine = new ScriptedEngine();
        engine.events = List.of(new OutputEvent("goal-1", "run-1", null, 1, EventType.INTERACTION_REQUIRED,
                Map.of("message", "确认预订吗？", "toolCallId", "call-1", "toolName", "ask_user")));
        CustomRestEngineController controller = new CustomRestEngineController(engine, new com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter());

        String body = answer(controller, "确认", Map.of());

        assertThat(body).contains("\"event\":\"interrupt_start\"", "确认预订吗？", "\"goal_id\":\"goal-1\"");
    }

    @Test
    void syncAnswer_ofAClarification_isTheQuestionWithTheGoals() {
        ScriptedEngine engine = new ScriptedEngine();
        engine.events = List.of(new OutputEvent(null, "run-1", null, 1, EventType.CLARIFICATION_REQUIRED,
                new Clarification("您指的是哪一项？", List.of(new Clarification.Choice("goal-1", "订酒店")))));
        CustomRestEngineController controller = new CustomRestEngineController(engine, new com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter());

        String body = answer(controller, "确认", Map.of());

        assertThat(body).contains("goal_clarification", "您指的是哪一项？", "订酒店");
    }

    @Test
    void syncAnswer_ofARejectedInput_isAnErrorInTheFormatOfTheProtocol() {
        ScriptedEngine engine = new ScriptedEngine();
        engine.failure = new EngineRequestException(RuntimeError.of(
                com.openjiuwen.service.spec.engine.RuntimeErrorCode.UNKNOWN_AGENT, "agent not hosted x"));
        CustomRestEngineController controller = new CustomRestEngineController(engine, new com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter());

        String body = answer(controller, "hi", Map.of());

        assertThat(body).contains("\"success\":false", "agent not hosted x", "\"event\":\"error\"");
    }

    private static String answer(CustomRestEngineController controller, String query, Map<String, Object> extra) {
        Map<String, Object> body = new java.util.LinkedHashMap<>(extra);
        body.put("input", Map.of("query", query));
        body.put("stream", false);
        WebAsyncTask<ResponseEntity<String>> task = (WebAsyncTask<ResponseEntity<String>>) controller.submit(body,
                "project", "edp-goal-agent", "conv-1", Map.of("x-user-id", "user-1"));
        try {
            return ((ResponseEntity<String>) task.getCallable().call()).getBody();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** An engine of the application that answers with fixed events. */
    private static final class ScriptedEngine implements RuntimeEngine {
        private volatile List<OutputEvent> events = List.of();
        private volatile RuntimeException failure;

        private ScriptedEngine() {
        }

        @Override
        public Mono<com.openjiuwen.service.spec.engine.Receipt> submit(InboundMessage message) {
            return Mono.empty();
        }

        @Override
        public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
            return Flux.fromIterable(events);
        }

        @Override
        public Mono<com.openjiuwen.service.spec.engine.Receipt> control(ControlCommand command) {
            return Mono.empty();
        }

        @Override
        public Mono<GoalExecutionView> goal(String goalId) {
            return Mono.empty();
        }

        @Override
        public Flux<GoalExecutionView> goals(GoalExecutionQuery query) {
            return Flux.empty();
        }

        @Override
        public Flux<OutputEvent> stream(InboundMessage message) {
            return failure == null ? Flux.fromIterable(events) : Flux.error(failure);
        }
    }

    @Test
    void goalEvents_afterTheGoalClosed_keepsTheKeyEventsWithTheirSequence() {
        // Given: a goal that was created and then closed by the agent.
        GoalService goals = new InMemoryGoalService();
        DefaultRuntimeEngine engine = new DefaultRuntimeEngine(
                id -> new GoalAgentRegistration(context -> InputDecision.newGoal(), () -> new ClosingHandler(goals)),
                null, goals);
        InboundMessage input = InboundMessage.userInput("agent-1", "session-1", "m1", SUBJECT,
                List.of(ContentPart.text("book a hotel")));
        engine.stream(input).collectList().block();
        String goalId = goals.query(new GoalQuery("agent-1", null, null, List.of(), null, null)).get(0).goalId();
        CustomRestEngineController controller = new CustomRestEngineController(engine,
                new com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter());

        // When
        List<String> frames = controller.goalEvents("agent-1", goalId, null, HEADERS)
                .map(frame -> String.valueOf(frame.data())).collectList().block();

        // Then: the key events of the goal come back in order, each naming the goal.
        assertThat(frames).as(() -> String.join("\n", frames)).extracting(CustomRestEngineControllerTest::eventOf)
                .containsExactly("goal_created", "goal_closed", "end");
        assertThat(controller.goalEvents("other-agent", goalId, null, HEADERS)
                .map(frame -> eventOf(String.valueOf(frame.data()))).collectList().block()).containsExactly("error");
        assertThat(frames).allMatch(frame -> frame.contains("\"goal_id\":\"" + goalId + "\""));
        engine.close();
    }

    @Test
    void goalEvents_goalOfAnotherUser_isRefused() {
        // Given: a goal of user-1 that is open.
        GoalService goals = new InMemoryGoalService();
        DefaultRuntimeEngine engine = new DefaultRuntimeEngine(
                id -> new GoalAgentRegistration(context -> InputDecision.newGoal(), AnsweringHandler::new), null,
                goals);
        InboundMessage input = InboundMessage.userInput("agent-1", "session-1", "m1", SUBJECT,
                List.of(ContentPart.text("book a hotel")));
        engine.stream(input).collectList().block();
        String goalId = goals.query(new GoalQuery("agent-1", null, null, List.of(), null, null)).get(0).goalId();
        CustomRestEngineController controller = new CustomRestEngineController(engine,
                new com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter());

        // When: another user subscribes to the events of the goal.
        List<String> frames = controller.goalEvents("agent-1", goalId, null, Map.of("x-user-id", "someone-else"))
                .map(frame -> String.valueOf(frame.data())).collectList().block();

        // Then: the refusal is one frame in the format of the protocol, as for a rejected input.
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).contains("\"event\":\"error\"").contains("another session or user");
        engine.close();
    }

    private static String eventOf(String frame) {
        int at = frame.indexOf("\"event\":\"");
        return at < 0 ? frame : frame.substring(at + 9, frame.indexOf('\"', at + 9));
    }

    private static final TrustedSubject SUBJECT = new TrustedSubject("tenant-1", "user-1", "default");

    private static final Map<String, String> HEADERS = Map.of("x-tenant-id", "tenant-1", "x-user-id", "user-1");

    /** A handler that answers and leaves the goal open. */
    private static final class AnsweringHandler implements AgentHandler {
        @Override
        public com.openjiuwen.service.spec.dto.QueryResponse query(com.openjiuwen.service.spec.dto.ServeRequest request) {
            throw new UnsupportedOperationException("the engine streams");
        }

        @Override
        public void streamQuery(com.openjiuwen.service.spec.dto.ServeRequest request, QueryStreamObserver observer) {
            observer.onNext(new com.openjiuwen.service.spec.dto.QueryChunk(
                    com.openjiuwen.service.spec.dto.QueryChunk.TYPE_CHUNK, "done"));
            observer.onComplete();
        }
    }

    /** A handler that closes the goal of its run at once. */
    private static final class ClosingHandler implements AgentHandler {
        private final GoalService goals;

        private ClosingHandler(GoalService goalService) {
            goals = goalService;
        }

        @Override
        public com.openjiuwen.service.spec.dto.QueryResponse query(com.openjiuwen.service.spec.dto.ServeRequest request) {
            throw new UnsupportedOperationException("the engine streams");
        }

        @Override
        public void streamQuery(com.openjiuwen.service.spec.dto.ServeRequest request, QueryStreamObserver observer) {
            GoalContext goal = goals.read(String.valueOf(request.getMetadata().get("runtime.goalId")));
            goal.setStatus(GoalStatus.CLOSED);
            goal.setOutcome(GoalOutcome.ACHIEVED);
            goal.setCloseReason(GoalCloseReason.COMPLETED);
            goals.commit(goal);
            observer.onComplete();
        }
    }
}
