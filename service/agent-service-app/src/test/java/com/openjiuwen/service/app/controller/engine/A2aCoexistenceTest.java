/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.api.autoconfigure.GoalApiAutoConfiguration;
import com.openjiuwen.service.api.goal.GoalQueryController;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration;
import com.openjiuwen.service.app.controller.a2a.A2aJsonRpcController;
import com.openjiuwen.service.app.engine.GoalAgentRegistry;
import com.openjiuwen.service.protocol.a2a.autoconfigure.A2aProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.a2a.transport.A2aEndpoint;
import com.openjiuwen.service.protocol.rest.autoconfigure.RestProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.rest.controller.RestAgentController;
import com.openjiuwen.service.protocol.rest.controller.RestEventController;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Host-level wiring, including the legacy SDK, the real engine and the new independent endpoints. */
class A2aCoexistenceTest {
    private static final TrustedSubject SUBJECT = new TrustedSubject("t", "u", "space", "p");
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RuntimeEngineAutoConfiguration.class,
                    RestProtocolAutoConfiguration.class, GoalApiAutoConfiguration.class,
                    A2aProtocolAutoConfiguration.class));

    // Register explicitly below. Component scanning must not enable MVC in WebFlux hosts.
    @EnableWebMvc
    static class Web {
    }

    @Test
    void existingSwitchesAndApplicationEngineStillWork() {
        runner.run(context -> assertThat(context).hasSingleBean(RuntimeEngine.class)
                .hasSingleBean(RestEventController.class).hasSingleBean(RestAgentController.class)
                .hasSingleBean(GoalQueryController.class).doesNotHaveBean(A2aEndpoint.class));
        runner.withPropertyValues("openjiuwen.service.engine.enabled=false").run(ctx ->
                assertThat(ctx).doesNotHaveBean(RuntimeEngine.class).doesNotHaveBean(RestAgentController.class)
                        .doesNotHaveBean(RestEventController.class).doesNotHaveBean(GoalQueryController.class));
        RuntimeEngine supplied = mock(RuntimeEngine.class);
        runner.withBean(RuntimeEngine.class, () -> supplied).run(context -> {
            assertThat(context).hasSingleBean(RuntimeEngine.class).hasSingleBean(RestAgentController.class);
            assertThat(context.getBean(RuntimeEngine.class)).isSameAs(supplied);
        });
        runner.withPropertyValues("openjiuwen.service.custom-rest.query-path=/legacy").run(ctx ->
                assertThat(ctx).doesNotHaveBean(RestAgentController.class).hasSingleBean(RestEventController.class)
                        .hasSingleBean(GoalQueryController.class));
    }

    @Test
    void bothProtocolsUseTheSameEngineAndLegacyTaskStoreRemainsSeparate() {
        runner.withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
                .withUserConfiguration(Web.class, A2aJsonRpcController.class)
                .withPropertyValues("openjiuwen.service.engine.a2a.enabled=true",
                        "openjiuwen.service.engine.a2a.agents=travel")
                .withBean(ServeOrchestrator.class, () -> mock(ServeOrchestrator.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(TaskStore.class).hasSingleBean(A2aEndpoint.class);
                    TaskStore old = context.getBean(TaskStore.class);
                    Task legacy = Task.builder().id("legacy").contextId("C1")
                            .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
                    old.save(legacy, false);
                    WaitingHandler handler = new WaitingHandler();
                    context.getBean(GoalAgentRegistry.class).register("travel", in -> InputDecision.newGoal(), () -> handler);
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
                    String getLegacy = """
                            {"jsonrpc":"2.0","id":3,"method":"GetTask","params":{"id":"legacy"}}""";
                    mvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON).content(getLegacy))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.result.id").value("legacy"));
                    String a2a = "/engine/a2a/travel";
                    var foreign = mvc.perform(post(a2a).contentType(MediaType.APPLICATION_JSON)
                            .requestAttr(EntryAccess.SUBJECT, SUBJECT).content(getLegacy)).andReturn();
                    mvc.perform(asyncDispatch(foreign)).andExpect(jsonPath("$.error.code").value(-32001));

                    var send = mvc.perform(post(a2a).contentType(MediaType.APPLICATION_JSON)
                            .requestAttr(EntryAccess.SUBJECT, SUBJECT).content("""
                            {"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":
                            {"messageId":"M1","contextId":"C1","role":"ROLE_USER","parts":[{"text":"book"}]}}}
                            """)).andReturn();
                    var response = mvc.perform(asyncDispatch(send)).andExpect(status().isOk()).andReturn().getResponse();
                    var task = new ObjectMapper().readTree(response.getContentAsByteArray()).at("/result/task");
                    assertThat(task.at("/status/state").asText()).isEqualTo("TASK_STATE_INPUT_REQUIRED");
                    String goal = task.at("/metadata/openjiuwen.runtime/goalId").asText();
                    assertThat(goal).isNotBlank();
                    assertThat(old.get(task.get("id").asText())).isNull();
                    mvc.perform(get("/v1/agents/travel/goals/" + goal).requestAttr(EntryAccess.SUBJECT, SUBJECT))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WAITING"));
                    var rest = mvc.perform(post("/v1/agents/travel/messages").contentType(MediaType.APPLICATION_JSON)
                            .requestAttr(EntryAccess.SUBJECT, SUBJECT).content("""
                            {"conversation_id":"C1","message_id":"M2","input":{"query":"second"},"stream":false}"""))
                            .andReturn();
                    mvc.perform(asyncDispatch(rest)).andExpect(status().isOk())
                            .andExpect(jsonPath("$.custom_rsp_data.event").value("task_input_required"));
                    assertThat(handler.count).hasValue(2);
                    assertThat(old.get("legacy")).isEqualTo(legacy);
                });
    }

    private static final class WaitingHandler implements AgentHandler {
        private final AtomicInteger count = new AtomicInteger();

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            count.incrementAndGet();
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("interactionId", "I7", "message", "OK?")));
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new AssertionError("unexpected query");
        }
    }
}
