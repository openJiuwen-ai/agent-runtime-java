/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.controller;

import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings;
import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings.Binding;
import com.openjiuwen.service.protocol.rest.codec.ProtocolDecodeException;
import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.DecodedInput;
import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.InboundRequest;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.output.AnswerBuffer;
import com.openjiuwen.service.protocol.rest.output.RestErrors;
import com.openjiuwen.service.protocol.rest.output.RestProjection;
import com.openjiuwen.service.protocol.rest.transport.RestExchange;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/** Ordinary messages use exactly one engine stream. Explicit controls use only control. */
@RestController
public final class RestAgentController {
    private final RuntimeEngine engine;
    private final RestBindings bindings;
    private final RestExchange exchange;

    public RestAgentController(RuntimeEngine engine, RestBindings bindings, RestExchange exchange) {
        this.engine = engine;
        this.bindings = bindings;
        this.exchange = exchange;
    }

    @PostMapping(path = "/v1/agents/{agentId}/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DeferredResult<Void> send(@PathVariable String agentId, HttpServletRequest request,
            HttpServletResponse response) {
        return exchange.execute(request, response, agentId, false, call -> {
            Binding binding = bindings.get(agentId, false);
            TrustedSubject subject = call.authenticate(binding);
            DecodedInput input = binding.decoder().decode(inbound(request, agentId, subject));
            validate(input);
            String session = input.conversationId();
            String action = input.control() == null ? "send" : input.control().name();
            call.authorize(action, Map.of("agentId", agentId, "sessionId", session), input.stream());
            if (input.control() != null) {
                return control(call, new ControlCommand(agentId, session, input.messageId(), input.target(),
                        input.control(), subject), input.stream());
            }
            if (input.purpose() != null && !bindings.directedReplies()) {
                throw RestErrors.failure(RuntimeErrorCode.UNSUPPORTED);
            }
            String id = input.messageId() == null ? UUID.randomUUID().toString() : input.messageId();
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (input.purpose() != null) {
                metadata.put("purpose", input.purpose());
            }
            if (!input.bodyFields().isEmpty()) {
                metadata.put("body", input.bodyFields());
            }
            InboundMessage message = new InboundMessage(agentId, session, id, subject,
                    List.of(ContentPart.text(input.query())), input.target(), Trigger.USER_INPUT, metadata);
            return answer(call, binding, message, input.stream());
        });
    }

    private Mono<Void> answer(RestExchange.Call call, Binding binding, InboundMessage message, boolean streaming) {
        RestProjection projection = new RestProjection(message.agentId(), message.sessionId(), binding.customizers());
        AnswerBuffer buffer = new AnswerBuffer();
        Flux<RestEvent> events = engine.stream(message)
                .mapNotNull(event -> projection.project(event).orElse(null))
                .switchIfEmpty(Flux.error(RestErrors.failure("UNCONFIRMED")))
                .takeUntil(event -> "task_input_required".equals(event.name())
                        || "goal_clarification".equals(event.name()) || "cancelled".equals(event.name()));
        if (streaming) {
            return call.stream(events.map(buffer::stream));
        }
        Mono<CallResult> answer = events.doOnNext(buffer::accept).then(Mono.fromCallable(buffer::finish))
                .timeout(exchange.timeout())
                .onErrorResume(TimeoutException.class, failure -> Mono.fromCallable(buffer::unconfirmed));
        return call.json(answer);
    }

    private Mono<Void> control(RestExchange.Call call, ControlCommand command, boolean stream) {
        Mono<RestEvent> result = engine.control(command).timeout(exchange.timeout())
                .switchIfEmpty(Mono.error(RestErrors.failure("UNCONFIRMED")))
                .map(receipt -> receipt(command, receipt));
        return stream ? call.stream(result.flux()) : call.json(result.map(value -> new CallResult(value, List.of())));
    }

    private static RestEvent receipt(ControlCommand command, Receipt receipt) {
        boolean accepted = receipt.status() == ReceiptStatus.ACCEPTED;
        String goal = command.target().goalId();
        if (!command.messageId().equals(receipt.messageId()) || accepted && !goal.equals(receipt.goalId())
                || receipt.goalId() != null && !goal.equals(receipt.goalId())) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        String name = command.action() == ControlAction.PAUSE_GOAL ? "pause_requested" : "cancel_requested";
        DisplayContext context = new DisplayContext(command.agentId(), command.sessionId(), goal, null,
                receipt.messageId());
        return new RestEvent(context, null, accepted ? name : "control_rejected",
                accepted ? "" : "Control rejected for this target", Map.of("status", receipt.status().name()));
    }

    private static InboundRequest inbound(HttpServletRequest request, String agent, TrustedSubject subject) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(AnswerBuffer.LIMIT + 1);
            if (bytes.length > AnswerBuffer.LIMIT) {
                throw new ProtocolDecodeException("request too large");
            }
            return new InboundRequest("POST", request.getRequestURI(), Map.of(), Map.of("agentId", agent),
                    Map.of(), bytes, agent, subject);
        } catch (IOException error) {
            throw new ProtocolDecodeException("unreadable message", error);
        }
    }

    /** Also applies to user-supplied decoders. No implicit fallback to a new goal. */
    private static void validate(DecodedInput input) {
        if (input == null || blank(input.conversationId()) || input.target() == null
                || input.messageId() != null && blank(input.messageId())) {
            throw new ProtocolDecodeException("invalid message");
        }
        Target target = input.target();
        if (target.runId() != null || target.goalId() != null && blank(target.goalId())) {
            throw new ProtocolDecodeException("invalid target");
        }
        if (input.control() != null) {
            if (blank(input.messageId()) || blank(target.goalId()) || input.control() == ControlAction.CANCEL_RUN
                    || input.query() != null || input.purpose() != null || !input.bodyFields().isEmpty()
                    || target.interactionId() != null || target.operationId() != null) {
                throw new ProtocolDecodeException("invalid control");
            }
        } else if (blank(input.query()) || (input.purpose() != null || target.interactionId() != null
                || target.operationId() != null) && (!"reply".equals(input.purpose()) || blank(target.goalId())
                || blank(target.interactionId()) || target.operationId() != null && blank(target.operationId()))) {
            throw new ProtocolDecodeException("invalid message or reply");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
