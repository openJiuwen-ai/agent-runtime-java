/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.ProtocolAdapter;
import com.openjiuwen.service.spec.engine.RunResult;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.OutboundResponse;
import com.openjiuwen.service.spec.security.AuthorizedResource;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InboundRequest;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.OutboundFrame;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.ProtocolDecodeException;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
@ConditionalOnProperty(name = "openjiuwen.service.engine.enabled", havingValue = "true", matchIfMissing = true)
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

    /** Route of the events of a goal: what happened so far, then what happens from now on. */
    public static final String GOAL_EVENTS_ROUTE = "/v1/agents/{agentId}/goals/{goalId}/events";

    private final RuntimeEngine engine;

    /** The protocol adapter of the application; the default one is for Custom REST. */
    private final ProtocolAdapter protocol;

    /** The default adapter, when the application did not register another one. */
    private final CustomRestProtocolAdapter custom;

    public CustomRestEngineController(RuntimeEngine engine, ProtocolAdapter protocolAdapter) {
        this.engine = engine;
        this.protocol = protocolAdapter;
        this.custom = protocolAdapter instanceof CustomRestProtocolAdapter rest ? rest : null;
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
    @AuthorizedResource(resource = "query", action = "execute", resourceIdProperty = "conversationId")
    public Object submit(@RequestBody Map<String, Object> body, @PathVariable("project_id") String projectId,
            @PathVariable("agent_id") String agentId, @PathVariable("conversation_id") String conversationId,
            @RequestHeader Map<String, String> headers) {
        InboundMessage message = protocol.decode(toRequest(body, projectId, agentId, conversationId, headers));
        if (isStreaming(body)) {
            return stream(message, agentId, conversationId);
        }
        return answer(message, agentId, conversationId);
    }

    /**
     * Streams the events of a goal: the ones the engine kept so far, then the ones it emits from
     * now on. A page that shows the goal subscribes this way, and finds the key events of the goal
     * again after it reloaded. The frames are those of the stream of an input.
     *
     * @param agentId agent identifier
     * @param goalId goal identifier
     * @param after sequence of the last event the caller already has; {@code null} starts from the
     *     first retained event
     * @param headers request headers, which name the user
     * @return the stream of frames
     */
    @GetMapping(GOAL_EVENTS_ROUTE)
    @AuthorizedResource(resource = "goal", action = "read", resourceIdProperty = "goalId")
    public SseEmitter events(@PathVariable("agentId") String agentId, @PathVariable("goalId") String goalId,
            @RequestParam(name = "after", required = false) Long after, @RequestHeader Map<String, String> headers) {
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(STREAM_TIMEOUT_MINUTES).toMillis());
        Flux<OutboundFrame> frames = goalEvents(agentId, goalId, after, headers);
        frames.subscribe(frame -> send(emitter, frame), failure -> {
            log.warn("Event stream of a goal failed agentId={} goalId={} errorType={}", agentId, goalId,
                    failure.getClass().getSimpleName(), failure);
            emitter.completeWithError(failure);
        }, emitter::complete);
        return emitter;
    }

    /**
     * The frames of the events of a goal: the ones the engine kept so far, then the live ones.
     *
     * @param agentId agent identifier
     * @param goalId goal identifier
     * @param after sequence of the last event the caller already has; {@code null} starts from the
     *     first retained event
     * @param headers request headers, which name the user
     * @return one frame per event
     */
    Flux<OutboundFrame> goalEvents(String agentId, String goalId, Long after, Map<String, String> headers) {
        Flux<OutputEvent> events = safe(engine.subscribe(new SubscriptionRequest(goalId, null, after,
                subjectOf(headers))));
        return custom == null ? protocol.encodeStream(events) : custom.frames(agentId, null, events);
    }

    private SseEmitter stream(InboundMessage message, String agentId, String conversationId) {
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(STREAM_TIMEOUT_MINUTES).toMillis());
        Flux<OutboundFrame> frames = custom == null ? protocol.encodeStream(safe(engine.stream(message)))
                : custom.frames(agentId, conversationId, CustomRestProtocolAdapter.controlReceiptOf(message),
                        safe(engine.stream(message)));
        frames.subscribe(frame -> send(emitter, frame),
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
        if (custom == null) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                    .body(String.valueOf(answerByProtocol(message, events).body()));
        }
        RuntimeError failure = events == null ? null : events.stream()
                .filter(event -> event.type() == EventType.ERROR && event.payload() instanceof RuntimeError)
                .map(event -> (RuntimeError) event.payload()).findFirst().orElse(null);
        if (failure != null && events.stream().noneMatch(event -> event.type() == EventType.RESULT
                || event.type() == EventType.MESSAGE)) {
            // The input was rejected before any goal received it.
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                    .body(String.valueOf(custom.encodeError(failure).body()));
        }
        String goalId = events == null ? null : events.stream().map(OutputEvent::goalId)
                .filter(java.util.Objects::nonNull).reduce((first, second) -> second).orElse(null);
        // The answer of a synchronous request is one frame. It is the most important thing the
        // run ended with: a question of the agent, a question of a remote capability, or else the
        // final answer.
        OutputEvent question = lastOf(events, EventType.INTERACTION_REQUIRED);
        if (lastOf(events, EventType.CLARIFICATION_REQUIRED) != null) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(String.valueOf(custom
                    .encodeClarification(agentId, conversationId,
                            (Clarification) lastOf(events, EventType.CLARIFICATION_REQUIRED).payload()).body()));
        }
        if (question != null && !(question.payload() instanceof Map<?, ?> ask && ask.containsKey("operationId"))) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(String.valueOf(custom
                    .encodeQuestion(agentId, conversationId, goalId, question.payload()).body()));
        }
        String text = events == null ? "" : finalText(events);
        boolean remoteQuestion = question != null;
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(String.valueOf(custom.encodeText(agentId, conversationId, goalId, text,
                        remoteQuestion ? Map.of("event", CustomRestProtocolAdapter.EVENT_TASK_INPUT_REQUIRED)
                                : CustomRestProtocolAdapter.controlReceiptOf(message)).body()));
    }

    /** The answer for a protocol adapter other than the default one, through the public contract. */
    private OutboundResponse answerByProtocol(InboundMessage message, List<OutputEvent> events) {
        List<OutputEvent> list = events == null ? List.of() : events;
        OutputEvent failure = lastOf(list, EventType.ERROR);
        if (failure != null && failure.payload() instanceof RuntimeError error) {
            return protocol.encodeError(error);
        }
        OutputEvent result = lastOf(list, EventType.RESULT);
        RunState state = RunState.ENDED;
        return protocol.encodeResult(new RunResult(list.isEmpty() ? message.messageId()
                : list.get(list.size() - 1).runId(), list.isEmpty() ? null : list.get(list.size() - 1).goalId(), state,
                result == null ? finalText(list) : result.payload(), null));
    }

    private static OutputEvent lastOf(List<OutputEvent> events, EventType type) {
        OutputEvent found = null;
        for (OutputEvent event : events == null ? List.<OutputEvent>of() : events) {
            if (event.type() == type) {
                found = event;
            }
        }
        return found;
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

    private InboundRequest toRequest(Map<String, Object> body, String projectId, String agentId,
            String conversationId, Map<String, String> headers) {
        Map<String, Object> json = body == null ? Map.of() : body;
        Map<String, List<String>> headerLists = new LinkedHashMap<>();
        headers.forEach((key, value) -> headerLists.put(key, value == null ? List.of() : List.of(value)));
        return new InboundRequest("POST", CustomRestProtocolAdapter.ROUTE, headerLists,
                Map.of("project_id", projectId, "agent_id", agentId, "conversation_id", conversationId), Map.of(),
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
