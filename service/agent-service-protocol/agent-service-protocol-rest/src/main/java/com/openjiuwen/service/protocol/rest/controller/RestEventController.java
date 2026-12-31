/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.controller;

import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings;
import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings.Binding;
import com.openjiuwen.service.protocol.rest.codec.ProtocolDecodeException;
import com.openjiuwen.service.protocol.rest.output.AnswerBuffer;
import com.openjiuwen.service.protocol.rest.output.RestProjection;
import com.openjiuwen.service.protocol.rest.transport.RestExchange;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.Map;
import java.util.OptionalLong;

/**
 * Read an existing goal's retained and live events. Ownership is checked by the engine.
 *
 * @since 0.1.6
 */
@RestController
public final class RestEventController {
    private final RuntimeEngine engine;
    private final RestBindings bindings;
    private final RestExchange exchange;

    public RestEventController(RuntimeEngine engine, RestBindings bindings, RestExchange exchange) {
        this.engine = engine;
        this.bindings = bindings;
        this.exchange = exchange;
    }

    /**
     * Replays retained events and follows the authorized goal until the stream ends.
     *
     * @param agentId identifier of the addressed agent
     * @param goalId identifier of the goal
     * @param request incoming HTTP request
     * @param response HTTP response to write
     * @return completion of the HTTP event subscription
     */
    @GetMapping("/v1/agents/{agentId}/goals/{goalId}/events")
    public DeferredResult<Void> subscribe(@PathVariable String agentId, @PathVariable String goalId,
            HttpServletRequest request, HttpServletResponse response) {
        return exchange.execute(request, response, agentId, true, call -> {
            Binding binding = bindings.get(agentId, true);
            TrustedSubject subject = call.authenticate(binding);
            call.authorize("subscribe", Map.of("agentId", agentId, "goalId", goalId), true);
            OptionalLong cursor = after(request);
            Long sequence = cursor.isPresent() ? cursor.getAsLong() : null;
            SubscriptionRequest subscription = new SubscriptionRequest(agentId, goalId, null, sequence, subject);
            RestProjection projection = new RestProjection(agentId, null);
            AnswerBuffer buffer = new AnswerBuffer();
            return call.stream(engine.subscribe(subscription)
                    .mapNotNull(projection::observation).map(buffer::stream));
        });
    }

    private static OptionalLong after(HttpServletRequest request) {
        String[] values = request.getParameterValues("after");
        OptionalLong query = cursor(request.getParameter("after"));
        OptionalLong header = cursor(request.getHeader("Last-Event-ID"));
        if (values != null && values.length > 1 || query.isPresent() && header.isPresent() && !query.equals(header)) {
            throw new ProtocolDecodeException("conflicting cursors");
        }
        return query.isPresent() ? query : header;
    }

    private static OptionalLong cursor(String value) {
        if (value == null) {
            return OptionalLong.empty();
        }
        try {
            if (!value.matches("[0-9]{1,19}")) {
                throw new ProtocolDecodeException("invalid cursor");
            }
            return OptionalLong.of(Long.parseLong(value));
        } catch (NumberFormatException overflow) {
            throw new ProtocolDecodeException("invalid cursor", overflow);
        }
    }
}
