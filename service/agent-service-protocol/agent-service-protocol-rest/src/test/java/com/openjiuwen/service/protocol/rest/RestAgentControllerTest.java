/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest;

import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings;
import com.openjiuwen.service.protocol.rest.controller.RestAgentController;
import com.openjiuwen.service.protocol.rest.controller.RestEventController;
import com.openjiuwen.service.protocol.rest.transport.RestExchange;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.security.EntryAccess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RestAgentControllerTest {
    static final String PATH = "/v1/agents/travel/messages";
    static final String EVENTS = "/v1/agents/travel/goals/G1/events";
    static final String QUERY = """
            {"conversation_id":"C1","message_id":"M1","input":{"query":"暂停一下"}}""";
    static final String CONTROL = """
            {"conversation_id":"C1","message_id":"M3","edp.control":{"goal_id":"G2","action":"pause"},"stream":false}""";
    static final TrustedSubject OWNER = new TrustedSubject("trusted", "user", "space", "p");

    final Script engine = new Script();
    final MockEnvironment properties = new MockEnvironment();
    final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

    MockMvc mvc() {
        RestBindings bindings = new RestBindings(properties, beans);
        RestExchange exchange = new RestExchange(null, Duration.ofMillis(700));
        return MockMvcBuilders.standaloneSetup(new RestAgentController(engine, bindings, exchange),
                new RestEventController(engine, bindings, exchange)).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"stream\":true", ",\"stream\":false"})
    void oneStreamAndOneAnswerForEachMode(String mode) throws Exception {
        String body = QUERY.replace("M1\"", "M1\"" + mode + ",\"user_id\":\"forged\",\"agent_id\":\"other\"");
        MockHttpServletResponse response = send(body);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).contains(mode.contains("false") ? "application/json" : "text/event-stream");
        assertThat(text(response)).contains("G1", "M1", "C1", "travel").doesNotContain("forged", "other");
        if (mode.contains("false")) {
            assertThat(text(response)).contains("\"output\":\"hello\"").containsOnlyOnce("hello");
        } else {
            assertThat(text(response)).contains("event: final_answer_chunk").doesNotContain("\"hello\"");
        }
        assertThat(engine.sent).singleElement().satisfies(input -> {
            assertThat(input.target()).isEqualTo(Target.none());
            assertThat(input.agentId()).isEqualTo("travel");
            assertThat(input.sessionId()).isEqualTo("C1");
            assertThat(input.subject()).isEqualTo(OWNER);
            assertThat(input.metadata()).isEmpty();
            assertThat(input.text()).isEqualTo("暂停一下");
        });
        assertThat(engine.controls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"input\":{\"query\":\"x\"}}", "{\"conversation_id\":\" \"}",
            "{\"conversation_id\":123,\"input\":{\"query\":\"x\"}}", "{\"conversation_id\":\"c\",\"input\":{}}",
            "{\"conversation_id\":\"c\",\"input\":{\"query\":\"x\"},\"stream\":\"false\"}",
            "{\"conversation_id\":\"c\",\"input\":{\"query\":\"x\"},\"goal_id\":\"\"}"})
    void invalidInputNeverReachesEngine(String body) throws Exception {
        assertThat(perform(mvc(), request(body).param("conversation_id", "c")).getStatus()).isEqualTo(400);
        assertThat(engine.sent).isEmpty();
    }

    @Test
    void noRouteAliasOrTrustInIdentityHeaders() throws Exception {
        mvc().perform(post("/v1/p/agents/travel/conversations/C1").contentType(MediaType.APPLICATION_JSON)
                .content(QUERY)).andExpect(status().isNotFound());
        assertThat(perform(mvc(), post(PATH).contentType(MediaType.APPLICATION_JSON)
                .header("X-User-Id", "forged").content(QUERY)).getStatus()).isEqualTo(401);
        assertThat(engine.sent).isEmpty();
    }

    @Test
    void explicitReplyIsGatedAndDoesNotLeakIntoNextInput() throws Exception {
        String reply = """
                {"conversation_id":"C1","goal_id":"G1","interaction_id":"I7","operation_id":"O1",
                 "purpose":"reply","input":{"query":"book"},"stream":false}""";
        assertThat(text(send(reply))).contains("UNSUPPORTED");
        assertThat(engine.sent).isEmpty();
        properties.setProperty("openjiuwen.service.engine.rest.directed-replies", "true");
        assertThat(send(reply).getStatus()).isEqualTo(200);
        assertThat(send(QUERY).getStatus()).isEqualTo(200);
        assertThat(engine.sent.get(0).target()).isEqualTo(new Target("G1", null, "I7", "O1"));
        assertThat(engine.sent.get(0).metadata()).containsExactlyEntriesOf(Map.of("purpose", "reply"));
        assertThat(engine.sent.get(1).target()).isEqualTo(Target.none());
    }

    @Test
    void onlyStructuredControlsProduceReceipts() throws Exception {
        for (String invalid : List.of(CONTROL.replace("\"message_id\":\"M3\",", ""),
                CONTROL.replace("\"goal_id\":\"G2\",", ""), CONTROL.replace("pause", "resume"),
                CONTROL.replace("\"stream\"", "\"input\":{\"query\":\"change\"},\"stream\""),
                CONTROL.replace("\"stream\"", "\"goal_id\":\"G1\",\"stream\""))) {
            assertThat(send(invalid).getStatus()).isEqualTo(400);
        }
        assertThat(engine.controls).isEmpty();
        MockHttpServletResponse receipt = send(CONTROL);
        assertThat(receipt.getStatus()).isEqualTo(202);
        assertThat(text(receipt)).contains("pause_requested", "ACCEPTED", "M3", "G2").doesNotContain("paused");
        assertThat(engine.controls.get(0).action()).isEqualTo(ControlAction.PAUSE_GOAL);
        String cancel = CONTROL.replace("pause", "cancel").replace("false", "true");
        assertThat(text(send(cancel))).containsOnlyOnce("event: cancel_requested");
        assertThat(engine.controls.get(1).action()).isEqualTo(ControlAction.CANCEL_GOAL);
        engine.control = Mono.just(Receipt.rejected("M3", "sensitive"));
        assertThat(text(send(cancel))).contains("REJECTED", "M3").doesNotContain("cancel_requested", "sensitive");
        engine.control = Mono.never();
        assertThat(send(CONTROL).getStatus()).isEqualTo(504);
        assertThat(engine.sent).isEmpty();
    }

    @Test
    void publicErrorsChangeEncodingAfterFirstFlush() throws Exception {
        engine.events = Flux.error(new EngineRequestException(RuntimeError.of(RuntimeErrorCode.OVERLOADED, "secret")));
        MockHttpServletResponse response = send(QUERY);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(text(response)).contains("OVERLOADED").doesNotContain("rejected", "run_id", "secret");
        engine.events = Flux.just(event(1, EventType.MESSAGE, "visible"), event(2, EventType.ERROR, "secret"));
        assertThat(text(send(QUERY))).contains("visible", "event: error", "EXECUTION_FAILED").doesNotContain("secret");
        assertThat(send(sync()).getStatus()).isEqualTo(500);
    }

    @Test
    void waitingReturnsWithoutFinishingTheGoal() throws Exception {
        engine.events = Flux.just(event(1, EventType.INTERACTION_REQUIRED, Map.of("interactionId", "I7",
                "operationId", "O1", "message", "Confirm?", "token", "secret"))).concatWith(Flux.never());
        for (String payload : List.of(QUERY, sync())) {
            assertThat(text(send(payload))).contains("G1", "I7", "O1", "Confirm?", "task_input_required")
                    .doesNotContain("secret");
        }
    }

    @Test
    void keepsApprovedTodoAndQuestionFieldsButNotToolOrReasoningData() throws Exception {
        engine.events = Flux.just(
                event(1, EventType.GOAL_STATE, new GoalStateChange("G1", GoalStateChange.Kind.WAITING,
                        "book", GoalWaitReason.USER_INPUT, null, null, null, null)),
                event(2, EventType.MESSAGE, Map.of("event", "think_chunk", "content", "secret")),
                event(3, EventType.MESSAGE, Map.of("type", "custom", "payload",
                        Map.of("event", "tool_output", "content", "secret"))),
                event(4, EventType.MESSAGE, Map.of("event", "todo_end", "data",
                        Map.of("id", "step1", "status", "SUCCEEDED", "internal", "secret"))),
                event(5, EventType.INTERACTION_REQUIRED, Map.of("message", "Which one?", "toolCallId", "internal",
                        "context", Map.of("stage_kind", "candidate_binding", "interrupt_id", "I7", "token", "secret"))));
        assertThat(text(send(QUERY))).contains("goal_waiting", "USER_INPUT", "step1", "SUCCEEDED", "Which one?",
                "candidate_binding", "I7").doesNotContain("secret", "internal", "think_chunk", "tool_output");
    }

    @Test
    void formalAnswerAndSuggestedServiceStaySeparate() throws Exception {
        engine.events = Flux.just(event(1, EventType.MESSAGE, Map.of("event", "message", "content", "update")),
                event(2, EventType.CUSTOM, Map.of("event", "service_recommendation", "content", "book hotel")),
                event(3, EventType.RESULT, Map.of("payload", Map.of("output", "{\"output\":\"done\"}",
                        "private", "secret"))));
        assertThat(text(send(sync()))).contains("\"output\":\"done\"", "\"recommendations\":[\"book hotel\"]")
                .doesNotContain("update", "secret").containsOnlyOnce("done");
        assertThat(text(send(QUERY))).contains("event: message", "event: service_lead_out", "book hotel")
                .containsOnlyOnce("done").doesNotContain("secret");
    }

    @Test
    void clarificationAndItsCandidateGoalsAreReturnedWithoutCreatingAnAnswer() throws Exception {
        engine.events = Flux.just(event(1, EventType.CLARIFICATION_REQUIRED, new Clarification("Which booking?",
                List.of(new Clarification.Choice("G2", "hotel")))));
        assertThat(text(send(sync()))).contains("goal_clarification", "G2", "hotel", "Which booking?", "\"output\":\"\"");
    }

    @Test
    void disconnectedWriterDisposesOnlyItsOwnFeed() throws Exception {
        CountDownLatch cancelled = new CountDownLatch(1);
        engine.events = Flux.just(event(1, EventType.MESSAGE, "first"))
                .concatWith(Flux.never()).doOnCancel(cancelled::countDown);
        var request = new MockHttpServletRequest("POST", PATH);
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(QUERY.getBytes(StandardCharsets.UTF_8));
        request.setAttribute(EntryAccess.SUBJECT, OWNER);
        var response = new MockHttpServletResponse() {
            @Override
            public void flushBuffer() {
                throw new java.io.UncheckedIOException(new IOException("client left"));
            }
        };
        RestBindings bindings = new RestBindings(properties, beans);
        RestExchange exchange = new RestExchange(null, Duration.ofSeconds(3));
        new RestAgentController(engine, bindings, exchange).send("travel", request, response);
        assertThat(cancelled.await(4, TimeUnit.SECONDS)).isTrue();
        assertThat(engine.controls).isEmpty();
        engine.events = Flux.just(event(2, EventType.RESULT, "second"));
        assertThat(text(send(sync()))).contains("second");
    }

    @Test
    void incompleteOrOversizedAnswerIsNotSuccess() throws Exception {
        engine.events = Flux.just(event(1, EventType.MESSAGE, "x".repeat(1024 * 1024)));
        assertThat(send(sync()).getStatus()).isEqualTo(502);
        engine.events = Flux.just(event(1, EventType.MESSAGE, "partial")).concatWith(Flux.never());
        MockHttpServletResponse expired = send(sync());
        assertThat(expired.getStatus()).isEqualTo(202);
        assertThat(text(expired)).contains("UNCONFIRMED").doesNotContain("partial");
        assertThat(engine.controls).isEmpty();
    }

    private String sync() {
        return QUERY.replace("\"input\"", "\"stream\":false,\"input\"");
    }

    MockHttpServletResponse send(String body) throws Exception {
        return perform(mvc(), request(body));
    }

    static MockHttpServletRequestBuilder request(String body) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).requestAttr(EntryAccess.SUBJECT, OWNER).content(body);
    }

    static MockHttpServletResponse perform(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        var result = mvc.perform(request).andReturn();
        result.getAsyncResult(4000);
        return mvc.perform(asyncDispatch(result)).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    static OutputEvent event(int seq, EventType type, Object data) {
        return new OutputEvent("G1", "R1", "M1", seq, type, data);
    }

    static final class Script implements RuntimeEngine {
        final List<InboundMessage> sent = new CopyOnWriteArrayList<>();
        final List<ControlCommand> controls = new CopyOnWriteArrayList<>();
        final List<SubscriptionRequest> subscriptions = new CopyOnWriteArrayList<>();
        Flux<OutputEvent> events = Flux.just(event(1, EventType.MESSAGE, "hel"),
                event(2, EventType.MESSAGE, "lo"), event(3, EventType.RESULT, "hello"));
        Mono<Receipt> control = Mono.just(Receipt.forGoal("M3", "G2"));

        @Override
        public Mono<Receipt> submit(InboundMessage message) {
            throw new AssertionError("REST must not submit and then stream");
        }

        @Override
        public Flux<OutputEvent> stream(InboundMessage message) {
            sent.add(message);
            return events;
        }

        @Override
        public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
            subscriptions.add(request);
            return events;
        }

        @Override
        public Mono<Receipt> control(ControlCommand command) {
            controls.add(command);
            return control;
        }
    }
}
