/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration;
import com.openjiuwen.service.spec.engine.Clarification;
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
}
