/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-wide {@link AgentHandler} that the service SDK's orchestrator talks to.
 *
 * <p>The SDK's orchestrator is built around one handler per process, while this instance builds one agent per
 * chat request because the model and the workspace are session state that is only known when the request
 * arrives. This handler reconciles the two: it is the singleton the orchestrator injects, and for every request
 * it resolves the per-request handler from the request itself and forwards to it.
 *
 * <p>The per-request handler is acquired in {@link #prepareTask(ServeRequest)} and released in
 * {@link #completeTask(Optional)}, which the orchestrator calls once in a {@code finally} block. That is the
 * lifecycle contract of the history-aware handler (stop the agent when the request ends, keep the process-wide
 * Runner), so the release does not depend on the execution reaching its own end.
 *
 * <p>Dispatch by conversation is table based rather than thread based: the SDK may drive one request from more
 * than one thread (the stream is pumped by an executor), so the handler acquired for a conversation is kept
 * under its conversation id and every forwarded call looks it up again.
 *
 * @since 2026-12-18
 */
public final class RoutingAgentHandler implements AgentHandler {
    private static final Logger log = LoggerFactory.getLogger(RoutingAgentHandler.class);

    /** Builds the handler that runs one request. */
    @FunctionalInterface
    public interface RequestHandlerFactory {
        /**
         * Builds a handler for one request. Called once per request, before the first forwarded call.
         *
         * @param request the request about to be processed
         * @return a handler that has not been started
         */
        AgentHandler build(ServeRequest request);
    }

    /** Builds the handler of one request from the model the request resolved to. */
    @FunctionalInterface
    public interface ModelBoundFactory {
        /**
         * Builds a handler for one request.
         *
         * @param profile the model the request was bound to
         * @param request the request about to be processed
         * @return a handler that has not been started
         */
        AgentHandler build(ModelProfile profile, ServeRequest request);
    }

    private final ModelBoundFactory factory;
    private final Map<String, AgentHandler> active = new ConcurrentHashMap<>();
    private final Map<String, Thread> runners = new ConcurrentHashMap<>();
    private final Map<String, ModelProfile> bound = new ConcurrentHashMap<>();

    /**
     * Creates the routing handler.
     *
     * @param factory builds the handler of one request from the bound model
     */
    public RoutingAgentHandler(ModelBoundFactory factory) {
        this.factory = factory;
    }

    /**
     * Announces the model of the request that is about to be served on a conversation.
     *
     * <p>The E2A handler resolves the model before it hands the request to the orchestrator, because the model
     * also selects the event mapper. The orchestrator then calls {@link #prepareTask(ServeRequest)}, which
     * consumes the binding to build the agent. A binding is single use: it is removed as soon as it is read.
     *
     * @param profile the resolved model
     * @param conversationId the conversation of the upcoming request
     */
    public void bind(ModelProfile profile, String conversationId) {
        bound.put(conversationId, profile);
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        String conversationId = conversationId(request);
        ModelProfile profile = bound.remove(conversationId);
        if (profile == null) {
            throw new IllegalStateException("No model is bound for conversation: " + conversationId);
        }
        AgentHandler handler = factory.build(profile, request);
        AgentHandler previous = active.putIfAbsent(conversationId, handler);
        if (previous != null) {
            discardQuietly(handler);
            throw new IllegalStateException("Conversation is already being processed: " + conversationId);
        }
        return Optional.of(conversationId);
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        taskToken.filter(String.class::isInstance).map(String.class::cast).ifPresent(conversationId -> {
            runners.remove(conversationId);
            AgentHandler handler = active.remove(conversationId);
            if (handler != null) {
                discardQuietly(handler);
            }
        });
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        return require(request).query(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        String conversationId = conversationId(request);
        AgentHandler handler = require(request);
        Thread previous = runners.putIfAbsent(conversationId, Thread.currentThread());
        if (previous != null) {
            throw new IllegalStateException("Conversation is already being served by another thread: "
                    + conversationId);
        }
        try {
            handler.streamQuery(request, observer);
        } finally {
            runners.remove(conversationId, Thread.currentThread());
        }
    }

    @Override
    public void clearSession(String conversationId) {
        AgentHandler handler = active.get(conversationId);
        if (handler != null) {
            handler.clearSession(conversationId);
        }
    }

    @Override
    public boolean supportsSessionOperations() {
        return false;
    }

    /**
     * Interrupts the agent that currently serves the conversation, without waiting for the execution to end.
     *
     * <p>Cancelling the stream, which the SDK does before it notifies the interrupt handlers, only stops the
     * frames from reaching the client; the model loop would keep running and spending tokens until it ends on
     * its own. Interrupting the thread that runs the loop is what makes it stop. The agent is not closed here:
     * closing stays with {@link #completeTask(Optional)}, which the orchestrator calls once the loop has
     * unwound, so resources are released exactly once and never while they are still in use.
     *
     * @param conversationId conversation to interrupt
     * @return whether an execution was running for the conversation
     */
    public boolean interrupt(String conversationId) {
        Thread runner = runners.get(conversationId);
        if (runner == null) {
            return false;
        }
        runner.interrupt();
        log.info("Interrupted the agent of conversation {}", conversationId);
        return true;
    }

    private AgentHandler require(ServeRequest request) {
        AgentHandler handler = active.get(conversationId(request));
        if (handler == null) {
            throw new IllegalStateException("No agent is prepared for conversation: " + conversationId(request));
        }
        return handler;
    }

    private static String conversationId(ServeRequest request) {
        String conversationId = request.getConversationId();
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversation_id is required");
        }
        return conversationId;
    }

    private static void discardQuietly(AgentHandler handler) {
        try {
            handler.stop();
        } catch (RuntimeException error) {
            log.warn("Stopping the request agent failed: {}", error.getMessage());
        }
    }
}
