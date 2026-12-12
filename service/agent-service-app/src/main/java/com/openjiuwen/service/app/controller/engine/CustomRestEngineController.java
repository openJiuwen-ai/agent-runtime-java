/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InboundRequest;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.OutboundFrame;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.ProtocolDecodeException;
import com.openjiuwen.service.engine.DefaultRuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncTask;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Custom REST entry point on the runtime engine.
 *
 * <p>The controller only reads the request and writes the response. The protocol plugin decodes
 * and encodes; the runtime engine does the work.
 *
 * <p>The entry takes the path of the existing Custom REST handler. An application that still configures
 * that handler ({@code openjiuwen.service.custom-rest.query-path}) keeps it, so the two never map the
 * same path.
 *
 * @since 0.1.6
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomRestEngineController.LegacyHandlerNotConfigured.class)
public class CustomRestEngineController {
    /** True when the application does not configure the existing Custom REST handler. */
    static class LegacyHandlerNotConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !context.getEnvironment().containsProperty("openjiuwen.service.custom-rest.query-path");
        }
    }

    private static final Logger log = LoggerFactory.getLogger(CustomRestEngineController.class);

    private static final long STREAM_TIMEOUT_MINUTES = 30;
    private static final Duration SYNC_TIMEOUT = Duration.ofMinutes(5);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RuntimeEngine engine;

    private final CustomRestProtocolAdapter adapter;

    public CustomRestEngineController(RuntimeEngine engine) {
        this.engine = engine;
        this.adapter = new CustomRestProtocolAdapter();
    }

    /**
     * Takes one input and answers with a stream of frames or with one response.
     *
     * @param body request body
     * @param agentId agent identifier
     * @param conversationId conversation identifier
     * @param headers request headers
     * @return a stream when the body asks for {@code stream:true}, otherwise one response
     */
    @PostMapping(CustomRestProtocolAdapter.ROUTE)
    public Object submit(@RequestBody Map<String, Object> body, @PathVariable("agent_id") String agentId,
            @PathVariable("conversation_id") String conversationId,
            @RequestHeader Map<String, String> headers) {
        InboundMessage message = adapter.decode(toRequest(body, agentId, conversationId, headers));
        if (isStreaming(body)) {
            return stream(message, agentId, conversationId);
        }
        return answer(message, agentId, conversationId);
    }

    private SseEmitter stream(InboundMessage message, String agentId, String conversationId) {
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(STREAM_TIMEOUT_MINUTES).toMillis());
        adapter.frames(agentId, conversationId, CustomRestProtocolAdapter.controlReceiptOf(message),
                safe(engine.stream(message))).subscribe(frame -> send(emitter, frame),
                failure -> {
                    log.warn("Custom REST stream failed agentId={} conversationId={} errorType={}", agentId,
                            conversationId, failure.getClass().getSimpleName(), failure);
                    emitter.completeWithError(failure);
                }, emitter::complete);
        return emitter;
    }

    private WebAsyncTask<ResponseEntity<String>> answer(InboundMessage message, String agentId, String conversationId) {
        // A run of an agent may take minutes; the default timeout of a synchronous request is too
        // short for that.
        return new WebAsyncTask<>(SYNC_TIMEOUT.toMillis(), () -> answerOf(message, agentId, conversationId));
    }

    private ResponseEntity<String> answerOf(InboundMessage message, String agentId, String conversationId) {
        List<OutputEvent> events = safe(engine.stream(message)).collectList().block(SYNC_TIMEOUT);
        RuntimeError failure = events == null ? null : events.stream()
                .filter(event -> event.type() == EventType.ERROR && event.payload() instanceof RuntimeError)
                .map(event -> (RuntimeError) event.payload()).findFirst().orElse(null);
        if (failure != null && events.stream().noneMatch(event -> event.type() == EventType.RESULT
                || event.type() == EventType.MESSAGE)) {
            // The input was rejected before any goal received it.
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                    .body(String.valueOf(adapter.encodeError(failure).body()));
        }
        String text = events == null ? "" : finalText(events);
        String goalId = events == null ? null : events.stream().map(OutputEvent::goalId)
                .filter(java.util.Objects::nonNull).reduce((first, second) -> second).orElse(null);
        boolean question = events != null && events.stream().anyMatch(event -> event.type() == EventType.CUSTOM
                && event.payload() instanceof Map<?, ?> status
                && DefaultRuntimeEngine.QUESTION_EVENT.equals(status.get("event")));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(String.valueOf(adapter.encodeText(agentId, conversationId, goalId, text,
                        question ? Map.of("event", DefaultRuntimeEngine.QUESTION_EVENT)
                                : CustomRestProtocolAdapter.controlReceiptOf(message)).body()));
    }

    /**
     * Turns a rejected input into an error event, so that the caller gets an answer in the format
     * of the protocol instead of a failed request.
     *
     * @param events output events of the engine
     * @return the events, with the rejection as an error event
     */
    private static Flux<OutputEvent> safe(Flux<OutputEvent> events) {
        return events.onErrorResume(com.openjiuwen.service.engine.EngineRequestException.class, rejection -> Flux.just(
                new OutputEvent(null, "rejected", null, 0, EventType.ERROR, rejection.getError())));
    }

    private InboundRequest toRequest(Map<String, Object> body, String agentId, String conversationId,
            Map<String, String> headers) {
        Map<String, Object> json = body == null ? Map.of() : body;
        Map<String, List<String>> headerLists = new LinkedHashMap<>();
        headers.forEach((key, value) -> headerLists.put(key, value == null ? List.of() : List.of(value)));
        return new InboundRequest("POST", CustomRestProtocolAdapter.ROUTE, headerLists,
                Map.of("project_id", "p", "agent_id", agentId, "conversation_id", conversationId), Map.of(),
                toJson(json), agentId, subjectOf(headers));
    }

    private static void send(SseEmitter emitter, OutboundFrame frame) {
        try {
            emitter.send(SseEmitter.event().data(String.valueOf(frame.data())));
        } catch (IOException | IllegalStateException failure) {
            log.debug("Custom REST stream closed by the client errorType={}", failure.getClass().getSimpleName());
        }
    }

    /** The final answer: the content of the last final-answer frame, or else the result of the run. */
    private static String finalText(List<OutputEvent> events) {
        String answer = "";
        for (OutputEvent event : events) {
            if (event.type() == EventType.RESULT) {
                answer = CustomRestProtocolAdapter.answerOf(event.payload());
            } else if (event.type() == EventType.MESSAGE && event.payload() instanceof Map<?, ?> raw
                    && raw.get("payload") instanceof Map<?, ?> frame
                    && "final_answer_chunk".equals(frame.get("event")) && frame.get("content") != null) {
                answer = CustomRestProtocolAdapter.answerOf(String.valueOf(frame.get("content")));
            } else if (event.type() == EventType.CUSTOM && event.payload() instanceof Map<?, ?> status
                    && DefaultRuntimeEngine.QUESTION_EVENT.equals(status.get("event"))
                    && status.get("content") != null) {
                answer = String.valueOf(status.get("content"));
            } else if (event.type() == EventType.INTERACTION_REQUIRED && event.payload() instanceof Map<?, ?> ask) {
                // No answer yet: the agent needs the user. Say what it asks.
                Object question = ask.containsKey("question") ? ask.get("question") : ask.get("message");
                answer = question == null ? "需要您的确认" : question.toString();
            }
        }
        return answer;
    }

    private static boolean isStreaming(Map<String, Object> body) {
        Object stream = body == null ? null : body.get("stream");
        return !(stream instanceof Boolean flag) || flag;
    }

    private static byte[] toJson(Map<String, Object> body) {
        try {
            return MAPPER.writeValueAsBytes(body);
        } catch (JsonProcessingException exception) {
            throw new ProtocolDecodeException("the body could not be encoded", exception);
        }
    }

    private static TrustedSubject subjectOf(Map<String, String> headers) {
        Map<String, String> flat = new LinkedHashMap<>();
        headers.forEach((key, value) -> flat.put(key.toLowerCase(), value));
        return new TrustedSubject(flat.get("x-tenant-id"), flat.getOrDefault("x-user-id", "anonymous"),
                flat.getOrDefault("x-space-id", "default"));
    }
}
