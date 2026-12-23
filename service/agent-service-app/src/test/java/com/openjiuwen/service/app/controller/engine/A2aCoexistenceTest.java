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
import com.openjiuwen.service.app.engine.RestSubjectResolver;
import com.openjiuwen.service.protocol.a2a.autoconfigure.A2aProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.a2a.transport.A2aEndpoint;
import com.openjiuwen.service.protocol.rest.autoconfigure.RestProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.rest.controller.RestAgentController;
import com.openjiuwen.service.protocol.rest.controller.RestEventController;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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
    private static final String MESSAGES = "/v1/agents/travel/messages";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RuntimeEngineAutoConfiguration.class,
                    RestProtocolAutoConfiguration.class, GoalApiAutoConfiguration.class,
                    A2aProtocolAutoConfiguration.class));

    // Register explicitly below. Component scanning must not enable MVC in WebFlux hosts.
    @EnableWebMvc
    static class Web {
    }

    @Test
    void hostCanSupplyAnEngineOrDisableTheEntry() {
        RuntimeEngine supplied = mock(RuntimeEngine.class);
        runner.withBean(RuntimeEngine.class, () -> supplied).run(context ->
                assertThat(context.getBean(RuntimeEngine.class)).isSameAs(supplied));
        runner.withPropertyValues("openjiuwen.service.engine.enabled=false").run(ctx ->
                assertThat(ctx).doesNotHaveBean(RuntimeEngine.class).doesNotHaveBean(RestAgentController.class)
                        .doesNotHaveBean(RestEventController.class).doesNotHaveBean(GoalQueryController.class));
    }

    @Test
    void restContinuesOnlyTheSelectedTaskAndLeavesLegacyStoreIsolated() {
        runner.withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
                .withBean(RestSubjectResolver.class, () -> headers -> {
                    if (!"ok".equals(headers.get("gateway"))) {
                        throw new IllegalArgumentException("invalid gateway");
                    }
                    return SUBJECT;
                })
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
                    var handler = new BookingHandler(context.getBean(GoalService.class), new AtomicInteger());
                    context.getBean(GoalAgentRegistry.class).register("travel", in -> InputDecision.newGoal(), () -> handler);
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
                    String getTask = """
                            {"jsonrpc":"2.0","id":3,"method":"GetTask","params":{"id":"%s"}}""";
                    String legacyRequest = getTask.formatted("legacy");
                    mvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON).content(legacyRequest))
                            .andExpect(jsonPath("$.result.id").value("legacy"));
                    assertThat(rpc(mvc, legacyRequest).at("/error/code").asInt()).isEqualTo(-32001);

                    JsonNode first = rpc(mvc, """
                            {"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":
                            {"messageId":"M1","contextId":"C1","role":"ROLE_USER","parts":[{"text":"book"}]}}}
                            """).at("/result/task");
                    assertThat(first.at("/status/state").asText()).isEqualTo("TASK_STATE_INPUT_REQUIRED");
                    String goal = first.path("id").asText();
                    assertThat(goal).isNotBlank().isEqualTo(first.at("/metadata/openjiuwen.runtime/goalId").asText());
                    assertThat(old.get(goal)).isNull();
                    String path = "/v1/agents/travel/goals/" + goal;
                    mvc.perform(get(path).requestAttr(EntryAccess.SUBJECT, SUBJECT))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WAITING"));
                    mvc.perform(get(path).header("gateway", "ok")).andExpect(status().isUnauthorized());
                    mvc.perform(post(MESSAGES).contentType(MediaType.APPLICATION_JSON).content("{}"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(get(path + "/events")).andExpect(status().isUnauthorized());

                    // Starting a second goal in C1 must leave the first question intact.
                    String read = getTask.formatted(goal);
                    JsonNode second = postJson(mvc, message(null, null));
                    assertThat(second.at("/custom_rsp_data/message_id").asText()).isNotBlank();
                    assertThat(second.path("goal_id").asText()).isNotBlank().isNotEqualTo(goal);
                    assertThat(second.at("/custom_rsp_data/event").asText()).isEqualTo("task_input_required");
                    assertThat(question(rpc(mvc, read))).isEqualTo("I1");
                    JsonNode reply = postJson(mvc, message("M3", goal));
                    assertThat(reply.path("goal_id").asText()).isEqualTo(goal);
                    assertThat(reply.at("/custom_rsp_data/interaction_id").asText()).isEqualTo("I3");
                    assertThat(question(rpc(mvc, read))).isEqualTo("I3");

                    // No A2A subscriber is connected while REST finishes the booking.
                    JsonNode booked = postJson(mvc, message("M4", goal));
                    assertThat(booked.path("output").asText()).isEqualTo("booked");
                    JsonNode done = rpc(mvc, read).path("result");
                    assertThat(done.at("/status/state").asText()).isEqualTo("TASK_STATE_COMPLETED");
                    assertThat(done.at("/status/message").isMissingNode()).isTrue();
                    assertThat(done.path("artifacts").findValuesAsText("name"))
                            .containsExactly("service_recommendation", "answer");
                    var events = mvc.perform(get(path + "/events").header("gateway", "ok")).andReturn();
                    assertThat(mvc.perform(asyncDispatch(events)).andExpect(status().isOk()).andReturn()
                            .getResponse().getContentAsString()).contains("booked");
                    var late = mvc.perform(message("M5", goal)).andReturn();
                    mvc.perform(asyncDispatch(late)).andExpect(status().isConflict())
                            .andExpect(jsonPath("$.custom_rsp_data.code").value("GOAL_CLOSED"));
                    assertThat(handler.calls()).hasValue(4);
                    assertThat(old.get("legacy")).isEqualTo(legacy);
                });
    }

    private static String question(JsonNode response) {
        assertThat(response.at("/result/status/state").asText()).isEqualTo("TASK_STATE_INPUT_REQUIRED");
        return response.at("/result/metadata/openjiuwen.runtime/interactionId").asText();
    }

    private static JsonNode rpc(MockMvc mvc, String body) throws Exception {
        return postJson(mvc, post("/engine/a2a/travel").requestAttr(EntryAccess.SUBJECT, SUBJECT).content(body));
    }

    private static MockHttpServletRequestBuilder message(String id, String goal) {
        var body = JSON.createObjectNode().put("conversation_id", "C1").put("stream", false);
        body.putObject("input").put("query", goal == null ? "second" : "yes");
        if (goal != null) {
            body.put("goal_id", goal).put("message_id", id);
        }
        return post(MESSAGES).header("gateway", "ok").contentType(MediaType.APPLICATION_JSON).content(body.toString());
    }

    private static JsonNode postJson(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        var result = mvc.perform(request.contentType(MediaType.APPLICATION_JSON)).andReturn();
        return JSON.readTree(mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsByteArray());
    }

    private record BookingHandler(GoalService goals, AtomicInteger calls) implements AgentHandler {
        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            int call = calls.incrementAndGet();
            if (call < 4) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT,
                        Map.of("interactionId", "I" + call, "message", "OK?")));
                return;
            }
            GoalRunObserver run = (GoalRunObserver) observer;
            run.outputPublisher().orElseThrow().publish(EventType.CUSTOM,
                    Map.of("event", "service_recommendation", "content", "book a ride"));
            var goal = goals.read(run.context().goalId());
            goal.setStatus(GoalStatus.CLOSED);
            goal.setWaitReason(null);
            goal.setCloseReason(GoalCloseReason.COMPLETED);
            goal.setOutcome(GoalOutcome.ACHIEVED);
            goals.commit(goal);
            observer.onComplete(new QueryResponse("booked", request.getConversationId()));
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new AssertionError("unexpected query");
        }
    }
}
