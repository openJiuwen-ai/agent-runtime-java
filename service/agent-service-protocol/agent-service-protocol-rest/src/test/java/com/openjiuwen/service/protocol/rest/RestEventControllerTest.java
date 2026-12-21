/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest;

import com.openjiuwen.service.protocol.rest.autoconfigure.RestProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.rest.codec.DefaultRestResponseEncoder;
import com.openjiuwen.service.protocol.rest.controller.RestAgentController;
import com.openjiuwen.service.protocol.rest.controller.RestEventController;
import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.DecodedInput;
import com.openjiuwen.service.protocol.rest.model.OutboundFrame;
import com.openjiuwen.service.protocol.rest.model.OutboundResponse;
import com.openjiuwen.service.protocol.rest.model.PublicContent;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.spi.RestOutputCustomizer;
import com.openjiuwen.service.protocol.rest.spi.RestRequestDecoder;
import com.openjiuwen.service.protocol.rest.spi.RestResponseEncoder;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.security.EntryAccess;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static com.openjiuwen.service.protocol.rest.RestAgentControllerTest.EVENTS;
import static com.openjiuwen.service.protocol.rest.RestAgentControllerTest.OWNER;
import static com.openjiuwen.service.protocol.rest.RestAgentControllerTest.QUERY;
import static com.openjiuwen.service.protocol.rest.RestAgentControllerTest.event;
import static com.openjiuwen.service.protocol.rest.RestAgentControllerTest.perform;
import static com.openjiuwen.service.protocol.rest.RestAgentControllerTest.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class RestEventControllerTest {
    private static final String ENTRY = "openjiuwen.service.entries.travel-rest.";
    private final RestAgentControllerTest host = new RestAgentControllerTest();

    @Test
    void cursorMustBeUnambiguousAndOwnershipIsCheckedOnlyByEngine() throws Exception {
        var mvc = host.mvc();
        assertThat(perform(mvc, get(EVENTS)).getStatus()).isEqualTo(401);
        assertThat(perform(mvc, get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER)
                .param("after", "1").header("Last-Event-ID", "2")).getStatus()).isEqualTo(400);
        assertThat(perform(mvc, get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER)
                .param("after", "-1")).getStatus()).isEqualTo(400);
        assertThat(host.engine.subscriptions).isEmpty();
        host.engine.events = Flux.error(new EngineRequestException(RuntimeError.of(RuntimeErrorCode.EVENT_GAP, "gap")));
        assertThat(perform(mvc, get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER)
                .header("Last-Event-ID", "100")).getStatus()).isEqualTo(409);
        assertThat(host.engine.subscriptions)
                .containsExactly(new SubscriptionRequest("travel", "G1", null, 100L, OWNER));
        assertThat(host.engine.sent).isEmpty();
        assertThat(host.engine.controls).isEmpty();
    }

    @Test
    void retainedFailureIsAnObservableEventWithACursorAndDoesNotPoisonReconnect() throws Exception {
        host.engine.events = Flux.just(event(102, EventType.ERROR, "secret"), event(103, EventType.RESULT, "recovered"));
        var response = perform(host.mvc(), get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER).param("after", "101"));
        assertThat(text(response)).contains("event: error", "id: 102", "EXECUTION_FAILED", "id: 103", "recovered")
                .doesNotContain("secret");
        assertThat(host.engine.sent).isEmpty();
    }

    @Test
    void namedExtensionHandlesPostAndEventsButOnlyDecodesPost() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        configure();
        host.beans.registerSingleton("decoder", (RestRequestDecoder) request -> {
            posts.incrementAndGet();
            assertThat(request.headers()).isEmpty();
            return DecodedInput.message("C1", "M1", request.body().length == 2, "customized")
                    .withBodyFields(Map.of("reference", "A1"));
        });
        host.beans.registerSingleton("encoder", new SplitEncoder());
        host.properties.setProperty(ENTRY + "decoder", "decoder");
        host.properties.setProperty(ENTRY + "encoder", "encoder");
        host.engine.events = Flux.just(event(101, EventType.PROGRESS, "flight_search"),
                event(102, EventType.RESULT, "ok"));
        assertThat(text(host.send("{}"))).contains("human readable", "event: extra");
        assertThat(text(host.send(QUERY))).contains("company_answer", "ok");
        var response = perform(host.mvc(), get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER).param("after", "100"));
        assertThat(text(response)).containsOnlyOnce("id: 102").doesNotContain("id: 101")
                .contains("human readable", "event: extra\nid: 102");
        assertThat(posts).hasValue(2);
        assertThat(host.engine.sent).allMatch(input -> input.text().equals("customized")
                && input.metadata().equals(Map.of("body", Map.of("reference", "A1"))));
    }

    @Test
    void presentationCannotChangeStatusOrHideAQuestion() throws Exception {
        configure();
        host.engine.events = Flux.just(event(1, EventType.PROGRESS, "hide"),
                event(2, EventType.MESSAGE, Map.of("event", "message", "content", "text", "key", "secret")),
                event(3, EventType.INTERACTION_REQUIRED, Map.of("interactionId", "I7", "question", "Confirm?",
                        "token", "secret")));
        assertThat(text(host.send(QUERY))).contains("text", "I7", "Confirm?").doesNotContain("hide", "secret", "fake");
        host.properties.setProperty(ENTRY + "events.enabled", "false");
        assertThat(perform(host.mvc(), get(EVENTS).requestAttr(EntryAccess.SUBJECT, OWNER)).getStatus()).isEqualTo(404);
        assertThat(host.engine.subscriptions).isEmpty();
    }

    @Test
    void postAndEventsAreIndependentlyConditional() {
        WebApplicationContextRunner context = new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RestProtocolAutoConfiguration.class));
        context.run(ctx -> assertThat(ctx).doesNotHaveBean(RestAgentController.class));
        WebApplicationContextRunner equipped = context.withBean(RuntimeEngine.class, () -> host.engine);
        equipped.run(ctx -> assertThat(ctx).hasSingleBean(RestAgentController.class).hasSingleBean(RestEventController.class));
        for (String property : List.of("openjiuwen.service.custom-rest.query-path=/legacy",
                "openjiuwen.service.engine.rest.post.enabled=false")) {
            equipped.withPropertyValues(property).run(ctx ->
                    assertThat(ctx).doesNotHaveBean(RestAgentController.class).hasSingleBean(RestEventController.class));
        }
        equipped.withPropertyValues("openjiuwen.service.engine.rest.events.enabled=false")
                .run(ctx -> assertThat(ctx).hasSingleBean(RestAgentController.class).doesNotHaveBean(RestEventController.class));
        equipped.withPropertyValues("openjiuwen.service.engine.rest.enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(RestAgentController.class).doesNotHaveBean(RestEventController.class));
        equipped.withPropertyValues(ENTRY + "protocol=rest", ENTRY + "agent-id=travel", ENTRY + "encoder=missing")
                .run(ctx -> assertThat(ctx).hasFailed());
        equipped.withPropertyValues(ENTRY + "protocol=rest", ENTRY + "agent-id=travel",
                "openjiuwen.service.entries.conflict.protocol=rest", "openjiuwen.service.entries.conflict.agent-id=travel")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    private void configure() {
        host.properties.setProperty(ENTRY + "protocol", "rest");
        host.properties.setProperty(ENTRY + "agent-id", "travel");
        host.properties.setProperty(ENTRY + "output-customizers[0]", "display");
        host.beans.registerSingleton("display", (RestOutputCustomizer) (context, content) -> {
            if (content.type() == EventType.PROGRESS) {
                return "hide".equals(content.text()) ? Optional.empty()
                        : Optional.of(content.withText("human readable"));
            }
            return Optional.of(new PublicContent(EventType.RESULT, "fake"));
        });
    }

    private static final class SplitEncoder implements RestResponseEncoder {
        private final DefaultRestResponseEncoder delegate = new DefaultRestResponseEncoder();

        @Override
        public OutboundResponse encodeResult(CallResult result) {
            return OutboundResponse.of(200, Map.of("company_answer", delegate.encodeResult(result).body()));
        }

        @Override
        public List<OutboundFrame> encodeEvent(RestEvent event) {
            return List.of(delegate.encodeEvent(event).get(0), new OutboundFrame("extra", Map.of("done", true)));
        }

        @Override
        public OutboundResponse encodeError(RuntimeError error) {
            return delegate.encodeError(error);
        }
    }
}
