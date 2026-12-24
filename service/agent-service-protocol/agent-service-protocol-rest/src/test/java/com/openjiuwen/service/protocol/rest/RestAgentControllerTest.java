/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest;

import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings;
import com.openjiuwen.service.protocol.rest.autoconfigure.RestProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.rest.codec.DefaultRestResponseEncoder;
import com.openjiuwen.service.protocol.rest.controller.RestAgentController;
import com.openjiuwen.service.protocol.rest.controller.RestEventController;
import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.DecodedInput;
import com.openjiuwen.service.protocol.rest.model.PublicContent;
import com.openjiuwen.service.protocol.rest.model.OutboundFrame;
import com.openjiuwen.service.protocol.rest.model.OutboundResponse;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.spi.RestOutputCustomizer;
import com.openjiuwen.service.protocol.rest.spi.RestRequestDecoder;
import com.openjiuwen.service.protocol.rest.spi.RestResponseEncoder;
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
import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.security.EntryAccess;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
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
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class RestAgentControllerTest {
    private static final String ENTRY = "openjiuwen.service.entries.travel-rest.";
    private static final String PATH = "/v1/agents/travel/messages";
    private static final String EVENTS = "/v1/agents/travel/goals/G1/events";
    private static final String QUERY = """
            {"conversation_id":"C1","message_id":"M1","input":{"query":"暂停一下"}}""";
    private static final String SYNC = QUERY.replace("\"input\"", "\"stream\":false,\"input\"");
    private static final String CONTROL = """
            {"conversation_id":"C1","message_id":"M3","edp.control":{"goal_id":"G2","action":"pause"},"stream":false}""";
    private static final TrustedSubject OWNER = new TrustedSubject("trusted", "user", "space", "p");

    private MockMvc mvc;
    private final Script engine = new Script();
    private final MockEnvironment properties = new MockEnvironment();
    private final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    private RestExchange exchange = new RestExchange(null, Duration.ofMillis(700));

    private void configure(RestResponseEncoder encoder) {
        beans.registerSingleton("encoder", encoder);
        properties.setProperty(ENTRY + "encoder", "encoder");
        properties.setProperty(ENTRY + "protocol", "rest");
        properties.setProperty(ENTRY + "agent-id", "travel");
        properties.setProperty(ENTRY + "output-customizers[0]", "display");
        beans.registerSingleton("display", (RestOutputCustomizer) (context, content) -> {
            if (content.type() == EventType.PROGRESS) {
                return "hide".equals(content.text()) ? Optional.empty()
                        : Optional.of(content.withText("human readable"));
            }
            return Optional.of("text".equals(content.text()) ? new PublicContent(EventType.RESULT, "fake")
                    : content.withText("display only"));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"stream\":true", ",\"stream\":false"})
    void oneStreamAndOneAnswerForEachMode(String mode) throws Exception {
        configure(new DefaultRestResponseEncoder());
        String body = QUERY.replace("M1\"", "M1\"" + mode + ",\"user_id\":\"forged\",\"agent_id\":\"other\"");
        MockHttpServletResponse response = send(body);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).contains(mode.contains("false") ? "application/json" : "text/event-stream");
        assertThat(text(response)).contains("G1", "M1", "C1", "travel").doesNotContain("forged", "other", "display only");
        if (mode.contains("false")) {
            assertThat(text(response)).contains("\"output\":\"go now\"").containsOnlyOnce("go now");
        } else {
            assertThat(text(response)).contains("event: final_answer_chunk", "\"go\"", "\" \"", "\"now\"")
                    .doesNotContain("go now");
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
        assertThat(perform(request(body).param("conversation_id", "c")).getStatus()).isEqualTo(400);
        assertThat(engine.sent).isEmpty();
    }

    @Test
    void untrustedHeadersCannotIdentifyACaller() throws Exception {
        assertThat(perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                .header("X-User-Id", "forged").content(QUERY)).getStatus()).isEqualTo(401);
        assertThat(engine.sent).isEmpty();
    }

    @Test
    void unsupportedDirectedReplyIsNotSubmittedAsOrdinaryInput() throws Exception {
        String reply = """
                {"conversation_id":"C1","goal_id":"G1","interaction_id":"I7","operation_id":"O1",
                 "purpose":"reply","input":{"query":"book"},"stream":false}""";
        assertThat(text(send(reply))).contains("UNSUPPORTED");
        assertThat(engine.sent).isEmpty();
    }

    @Test
    void onlyStructuredControlsProduceReceipts() throws Exception {
        exchange = new RestExchange(request -> "G2".equals(request.extensions().get("goalId"))
                && "p".equals(request.extensions().get("projectId"))
                ? AuthorizationResult.allow() : AuthorizationResult.deny("wrong scope"), exchange.timeout());
        for (String invalid : List.of(CONTROL.replace("\"message_id\":\"M3\",", ""),
                CONTROL.replace("\"goal_id\":\"G2\",", ""), CONTROL.replace("pause", "abort"),
                CONTROL.replace("\"stream\"", "\"input\":{\"query\":\"change\"},\"stream\""),
                CONTROL.replace("\"stream\"", "\"goal_id\":\"G1\",\"stream\""))) {
            assertThat(send(invalid).getStatus()).isEqualTo(400);
        }
        assertThat(engine.controls).isEmpty();
        MockHttpServletResponse receipt = send(CONTROL);
        assertThat(receipt.getStatus()).isEqualTo(202);
        assertThat(text(receipt)).contains("pause_requested", "ACCEPTED", "M3", "G2").doesNotContain("paused");
        String cancel = CONTROL.replace("pause", "cancel").replace("false", "true");
        assertThat(text(send(cancel))).containsOnlyOnce("event: cancel_requested");
        MockHttpServletResponse resume = send(CONTROL.replace("pause", "resume"));
        assertThat(resume.getStatus()).isEqualTo(202);
        assertThat(text(resume)).contains("resume_requested").doesNotContain("goal_resumed");
        assertThat(engine.controls).extracting(ControlCommand::action)
                .containsExactly(ControlAction.PAUSE_GOAL, ControlAction.CANCEL_GOAL, ControlAction.RESUME_GOAL);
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
        assertThat(send(SYNC).getStatus()).isEqualTo(500);
    }

    @Test
    void waitingDeliversThePublicQuestionWithoutWaitingForGoalCompletion() throws Exception {
        engine.events = Flux.just(
                event(1, EventType.GOAL_STATE, new GoalStateChange("G1", GoalStateChange.Kind.WAITING,
                        "book", GoalWaitReason.USER_INPUT, null, null, null, null)),
                event(2, EventType.MESSAGE, Map.of("event", "private", "content", "secret")),
                event(3, EventType.PROGRESS, "Checking inventory"),
                event(4, EventType.INTERACTION_REQUIRED, Map.of("message", "Confirm?", "interactionId", "I7",
                        "operationId", "O1", "context", Map.of("interrupt_id", "Q1", "token", "secret"))))
                .concatWith(Flux.never());
        String stream = text(send(QUERY));
        assertThat(stream).contains("goal_waiting", "USER_INPUT", "Checking inventory");
        for (String body : List.of(stream, text(send(SYNC)))) {
            assertThat(body).contains("G1", "I7", "O1", "Q1", "Confirm?", "task_input_required")
                    .doesNotContain("secret");
        }
    }

    @Test
    void formalAnswerAndSuggestedServiceStaySeparate() throws Exception {
        engine.events = Flux.just(event(1, EventType.MESSAGE, Map.of("event", "message", "content", "update")),
                event(2, EventType.CUSTOM, Map.of("event", "service_recommendation", "content", "book hotel")),
                event(3, EventType.RESULT, "done"));
        assertThat(text(send(SYNC))).contains("\"output\":\"done\"", "\"recommendations\":[\"book hotel\"]")
                .doesNotContain("update", "secret").containsOnlyOnce("done");
        assertThat(text(send(QUERY))).contains("event: message", "event: service_lead_out", "book hotel")
                .containsOnlyOnce("done").doesNotContain("secret");
    }

    @Test
    void clarificationAndItsCandidateGoalsAreReturnedWithoutCreatingAnAnswer() throws Exception {
        engine.events = Flux.just(event(1, EventType.CLARIFICATION_REQUIRED, new Clarification("Which booking?",
                List.of(new Clarification.Choice("G2", "hotel")))));
        assertThat(text(send(SYNC))).contains("goal_clarification", "G2", "hotel", "Which booking?", "\"output\":\"\"");
    }

    @Test
    void disconnectedWriterDisposesOnlyItsOwnFeed() throws Exception {
        CountDownLatch cancelled = new CountDownLatch(1);
        engine.events = Flux.just(event(1, EventType.MESSAGE, "first"))
                .concatWith(Flux.never()).doOnCancel(cancelled::countDown);
        var request = request(QUERY).buildRequest(new MockServletContext());
        var response = new MockHttpServletResponse() {
            @Override
            public void flushBuffer() {
                throw new java.io.UncheckedIOException(new IOException("client left"));
            }
        };
        RestBindings bindings = new RestBindings(properties, beans);
        new RestAgentController(engine, bindings, exchange).send("travel", request, response);
        assertThat(cancelled.await(4, TimeUnit.SECONDS)).isTrue();
        assertThat(engine.controls).isEmpty();
        engine.events = Flux.just(event(2, EventType.RESULT, "second"));
        assertThat(text(send(SYNC))).contains("second");
    }

    @Test
    void answer_remoteStillPendingDoesNotPromotePartialText() throws Exception {
        engine.events = Flux.just(event(1, EventType.MESSAGE, "searching"),
                event(2, EventType.GOAL_STATE, new GoalStateChange("G1", GoalStateChange.Kind.WAITING,
                        "book", GoalWaitReason.EXTERNAL_RESULT, null, null, null, null)));
        var response = send(SYNC);
        assertThat(response.getStatus()).isEqualTo(202);
        assertThat(text(response)).contains("in_progress").doesNotContain("searching");
    }

    @Test
    void answer_repeatedFinalTextCountsOnlyOnce() throws Exception {
        String body = "x".repeat(600_000);
        engine.events = Flux.just(event(1, EventType.MESSAGE, body), event(2, EventType.RESULT, body));
        var response = send(SYNC);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(text(response)).containsOnlyOnce(body);
    }

    @Test
    void incompleteOrOversizedAnswerIsNotSuccess() throws Exception {
        engine.events = Flux.just(event(1, EventType.MESSAGE, "x".repeat(1024 * 1024)));
        assertThat(send(SYNC).getStatus()).isEqualTo(502);
        engine.events = Flux.just(event(1, EventType.MESSAGE, "partial")).concatWith(Flux.never());
        MockHttpServletResponse expired = send(SYNC);
        assertThat(expired.getStatus()).isEqualTo(202);
        assertThat(text(expired)).contains("UNCONFIRMED").doesNotContain("partial");
        assertThat(engine.controls).isEmpty();
    }

    @Nested
    class EventsAndExtensions {
        @Test
        void cursorMustBeUnambiguousAndExpiredHistoryReturnsConflict() throws Exception {
            assertThat(perform(get(EVENTS)).getStatus()).isEqualTo(401);
            assertThat(perform(observe().param("after", "1").header("Last-Event-ID", "2")).getStatus())
                    .isEqualTo(400);
            assertThat(perform(observe().param("after", "-1")).getStatus()).isEqualTo(400);
            assertThat(engine.subscriptions).isEmpty();
            engine.events = Flux.error(new EngineRequestException(RuntimeError.of(RuntimeErrorCode.EVENT_GAP, "gap")));
            assertThat(perform(observe().header("Last-Event-ID", "100")).getStatus()).isEqualTo(409);
            assertThat(engine.subscriptions)
                    .containsExactly(new SubscriptionRequest("travel", "G1", null, 100L, OWNER));
            assertThat(engine.sent).isEmpty();
            assertThat(engine.controls).isEmpty();
        }

        @Test
        void retainedFailureIsAnObservableEventWithACursorAndDoesNotPoisonReconnect() throws Exception {
            engine.events = Flux.just(event(102, EventType.ERROR, "secret"), event(103, EventType.RESULT, "recovered"));
            var response = perform(observe().param("after", "101"));
            assertThat(text(response)).contains("event: error", "id: 102", "EXECUTION_FAILED", "id: 103", "recovered")
                    .doesNotContain("secret");
            assertThat(engine.sent).isEmpty();
        }

        @Test
        void namedExtensionHandlesPostAndEventsButOnlyDecodesPost() throws Exception {
            AtomicInteger posts = new AtomicInteger();
            configure(new SplitEncoder(false));
            beans.registerSingleton("decoder", (RestRequestDecoder) request -> {
                posts.incrementAndGet();
                assertThat(request.agentId()).isEqualTo("travel");
                assertThat(request.subject()).isEqualTo(OWNER);
                return DecodedInput.message("C1", "M1", request.body().length == 2, "customized")
                        .withBodyFields(Map.of("reference", "A1"));
            });
            properties.setProperty(ENTRY + "decoder", "decoder");
            engine.events = Flux.just(event(101, EventType.PROGRESS, "flight_search"),
                    event(102, EventType.RESULT, "ok"));
            assertThat(text(send("{}"))).contains("human readable", "event: extra");
            assertThat(text(send(QUERY))).contains("company_answer", "ok");
            var response = perform(observe().param("after", "100"));
            assertThat(text(response)).containsOnlyOnce("id: 102").doesNotContain("id: 101")
                    .contains("human readable", "event: extra\nid: 102");
            assertThat(posts).hasValue(2);
            assertThat(engine.sent).allMatch(input -> input.text().equals("customized")
                    && input.metadata().equals(Map.of("body", Map.of("reference", "A1"))));
        }

        @Test
        void wrongFieldOrWrongFrameCannotBeRepairedByRepeatingAValueElsewhere() throws Exception {
            configure(new SplitEncoder(true));
            engine.events = Flux.just(event(1, EventType.RESULT, "done"));
            for (String body : List.of(QUERY, SYNC)) {
                assertThat(text(send(body))).contains("UNCONFIRMED").doesNotContain("other", "done");
            }
            var response = perform(observe());
            assertThat(text(response)).contains("UNCONFIRMED").doesNotContain("other", "id: 1");
        }

        @Test
        void presentationCannotRewriteQuestionsOrExposePrivateFields() throws Exception {
            configure(new DefaultRestResponseEncoder());
            engine.events = Flux.just(event(1, EventType.PROGRESS, "hide"),
                    event(2, EventType.MESSAGE, Map.of("event", "message", "content", "text", "key", "secret")),
                    event(3, EventType.INTERACTION_REQUIRED, Map.of("interactionId", "I7", "question", "Confirm?",
                            "token", "secret")));
            assertThat(text(send(QUERY))).contains("text", "I7", "Confirm?").doesNotContain("hide", "secret", "fake");
        }

        @Test
        void disabledEventsDoNotSubscribe() throws Exception {
            configure(new DefaultRestResponseEncoder());
            properties.setProperty(ENTRY + "events.enabled", "false");
            assertThat(perform(observe()).getStatus()).isEqualTo(404);
            assertThat(engine.subscriptions).isEmpty();
        }

        @Test
        void postAndEventsAreIndependentlyConditional() {
            var context = new WebApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(RestProtocolAutoConfiguration.class));
            context.run(ctx -> assertThat(ctx).doesNotHaveBean(RestAgentController.class)
                    .doesNotHaveBean(RestEventController.class));
            var equipped = context.withBean(RuntimeEngine.class, () -> engine);
            equipped.withPropertyValues("openjiuwen.service.security.enabled=true",
                    "openjiuwen.service.security.auth.enabled=true").run(ctx -> assertThat(ctx).hasFailed());
            for (String property : List.of("openjiuwen.service.custom-rest.query-path=/legacy",
                    "openjiuwen.service.engine.rest.post.enabled=false")) {
                equipped.withPropertyValues(property).run(ctx ->
                        assertThat(ctx).doesNotHaveBean(RestAgentController.class).hasSingleBean(RestEventController.class));
            }
            equipped.withPropertyValues("openjiuwen.service.engine.rest.events.enabled=false")
                    .run(ctx -> assertThat(ctx).hasSingleBean(RestAgentController.class)
                            .doesNotHaveBean(RestEventController.class));
            for (String property : List.of("openjiuwen.service.ingress=legacy-a2a",
                    "openjiuwen.service.engine.rest.enabled=false")) {
                equipped.withPropertyValues(property).run(ctx -> assertThat(ctx)
                        .doesNotHaveBean(RestAgentController.class).doesNotHaveBean(RestEventController.class));
            }
            equipped.withPropertyValues(ENTRY + "protocol=rest", ENTRY + "agent-id=travel", ENTRY + "encoder=missing")
                    .run(ctx -> assertThat(ctx).hasFailed());
            equipped.withPropertyValues(ENTRY + "protocol=rest", ENTRY + "agent-id=travel",
                    "openjiuwen.service.entries.conflict.protocol=rest", "openjiuwen.service.entries.conflict.agent-id=travel")
                    .run(ctx -> assertThat(ctx).hasFailed());
        }

        private static MockHttpServletRequestBuilder observe() {
            return get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER);
        }

        private record SplitEncoder(boolean corruptGoal) implements RestResponseEncoder {
            private static final DefaultRestResponseEncoder DEFAULT = new DefaultRestResponseEncoder();
            private static final Map<String, String> WRONG = Map.of("goal_id", "other", "note", "G1", "output", "done");

            @Override
            public String fieldPath(String pointer, boolean streaming) {
                return streaming ? pointer : "/company_answer" + pointer;
            }

            @Override
            public OutboundResponse encodeResult(CallResult result) {
                var body = corruptGoal ? WRONG : DEFAULT.encodeResult(result).body();
                return OutboundResponse.of(200, Map.of("company_answer", body));
            }

            @Override
            public List<OutboundFrame> encodeEvent(RestEvent event) {
                var original = DEFAULT.encodeEvent(event).get(0);
                return corruptGoal ? List.of(new OutboundFrame("result", WRONG), original)
                        : List.of(original, new OutboundFrame("extra", Map.of("done", true)));
            }

            @Override
            public OutboundResponse encodeError(RuntimeError error) {
                return DEFAULT.encodeError(error);
            }
        }
    }

    private MockHttpServletResponse send(String body) throws Exception {
        return perform(request(body));
    }

    private static MockHttpServletRequestBuilder request(String body) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).requestAttr(EntryAccess.SUBJECT, OWNER).content(body);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        if (mvc == null) {
            RestBindings bindings = new RestBindings(properties, beans);
            mvc = MockMvcBuilders.standaloneSetup(new RestAgentController(engine, bindings, exchange),
                    new RestEventController(engine, bindings, exchange)).build();
        }
        var result = mvc.perform(request).andReturn();
        result.getAsyncResult(4000);
        return mvc.perform(asyncDispatch(result)).andReturn().getResponse();
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static OutputEvent event(int seq, EventType type, Object data) {
        return new OutputEvent("G1", "R1", "M1", seq, type, data);
    }

    private static final class Script implements RuntimeEngine {
        final List<InboundMessage> sent = new CopyOnWriteArrayList<>();
        final List<ControlCommand> controls = new CopyOnWriteArrayList<>();
        final List<SubscriptionRequest> subscriptions = new CopyOnWriteArrayList<>();
        Flux<OutputEvent> events = Flux.just(event(1, EventType.MESSAGE, "go"),
                event(2, EventType.MESSAGE, Map.of("event", "final_answer_chunk", "content", " ")),
                event(3, EventType.MESSAGE, "now"), event(4, EventType.RESULT, "go now"));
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
