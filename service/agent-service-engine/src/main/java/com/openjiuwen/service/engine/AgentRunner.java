/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.GoalAgentHandler;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.engine.RemoteCallRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Calls an agent once for one input of a goal and sorts what the agent emits into events.
 *
 * <p>The call is blocking; the caller runs it on a thread set aside for that purpose. While the
 * agent emits, the runner turns each chunk into an output event and hands it to the engine. The
 * agent is asked to stop when the goal was cancelled.
 *
 * @since 0.1.6
 */
final class AgentRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentRunner.class);

    /** How a call to the agent ended. */
    enum Outcome {
        /** The agent needs the user to answer. */
        WAITING_FOR_USER,
        /** The agent asked for a remote call. */
        WAITING_FOR_REMOTE,
        /** The agent finished its work. */
        ENDED,
        /** The agent failed. */
        FAILED,
        /** The goal was cancelled while the agent ran. */
        CANCELLED
    }

    /** Receives the output events of the call. The engine assigns the run and the sequence. */
    interface Emitter {

        /**
         * Emits one event.
         *
         * @param type event type
         * @param payload event content
         * @param messageId message the event belongs to
         */
        void emit(EventType type, Object payload, String messageId);
    }

    private final GoalAgentHandler handler;

    AgentRunner(GoalAgentHandler handler) {
        this.handler = handler;
    }

    /**
     * The result of one call to the agent.
     *
     * @param outcome how the call ended
     * @param interrupts the requests for the user to answer that the agent emitted
     * @param remoteCalls the remote calls the agent asked for
     * @param result what the agent returned
     * @param error description of a failure
     */
    record Round(Outcome outcome, List<Map<String, Object>> interrupts, List<RemoteCallRequest> remoteCalls,
            Object result, RuntimeError error) {

        Round {
            interrupts = List.copyOf(interrupts);
            remoteCalls = List.copyOf(remoteCalls);
        }
    }

    /**
     * Calls the agent once.
     *
     * @param goal the goal, or the run without a goal, that the agent is called for
     * @param request the request that carries the input
     * @param emit where to hand the output events to
     * @param messageId identifier of the input being processed
     * @return the result of the call
     */
    Round run(GoalRecord goal, ServeRequest request, Emitter emit, String messageId) {
        List<Map<String, Object>> interrupts = new ArrayList<>();
        List<RemoteCallRequest> remoteCalls = new ArrayList<>();
        List<RuntimeError> errors = new ArrayList<>();
        List<Object> results = new ArrayList<>();
        try {
            GoalRunObserver observer = new GoalRunObserver() {
                @Override
                public void onNext(QueryChunk chunk) {
                    collect(chunk, interrupts, errors, results, emit, messageId);
                }

                @Override
                public void remoteCall(RemoteCallRequest request) {
                    // The agent asks the runtime engine to make the call; it is not an interrupt.
                    remoteCalls.add(request);
                    emit.emit(EventType.REMOTE_CALL, request, messageId);
                }

                @Override
                public void onError(Throwable error) {
                    errors.add(toError(error));
                }

                @Override
                public void onComplete() {
                    // The result, when there is one, arrives through onComplete(QueryResponse).
                }

                @Override
                public void onComplete(QueryResponse response) {
                    if (response != null) {
                        results.add(response.getResult());
                    }
                }

                @Override
                public boolean isCancelled() {
                    return goal.isCancelled();
                }
            };
            handler.run(request, observer);
        } catch (RuntimeException | Error error) {
            log.warn("Agent call failed goalId={} errorType={}", goal.id(), error.getClass().getSimpleName(), error);
            errors.add(toError(error));
        }
        return outcomeOf(goal, interrupts, remoteCalls, errors, results);
    }

    private static void collect(QueryChunk chunk, List<Map<String, Object>> interrupts,
            List<RuntimeError> errors, List<Object> results, Emitter emit, String messageId) {
        String type = chunk.getType() == null ? QueryChunk.TYPE_CHUNK : chunk.getType();
        switch (type) {
            case QueryChunk.TYPE_INTERRUPT:
                // A remote call is not an interrupt: the agent reports it through
                // GoalRunObserver.remoteCall. What is left asks the user to answer.
                interrupts.addAll(UserInterrupts.of(chunk.getData()));
                break;
            case QueryChunk.TYPE_CHUNK:
                results.add(chunk.getData());
                emit.emit(EventType.MESSAGE, chunk.getData(), messageId);
                break;
            case QueryChunk.TYPE_REMOTE_AGENT_OUTPUT:
                emit.emit(EventType.ARTIFACT, chunk.getData(), messageId);
                break;
            case QueryChunk.TYPE_ERROR:
                errors.add(toError(chunk.getData()));
                break;
            case QueryChunk.TYPE_CANCEL:
            default:
                log.debug("Chunk type {} is not turned into an event", type);
                break;
        }
    }

    private static Round outcomeOf(GoalRecord goal, List<Map<String, Object>> interrupts,
            List<RemoteCallRequest> remoteCalls, List<RuntimeError> errors, List<Object> results) {
        if (goal.isCancelled()) {
            return new Round(Outcome.CANCELLED, interrupts, remoteCalls, lastOf(results), null);
        }
        if (!errors.isEmpty()) {
            return new Round(Outcome.FAILED, interrupts, remoteCalls, lastOf(results), errors.get(errors.size() - 1));
        }
        if (!remoteCalls.isEmpty()) {
            return new Round(Outcome.WAITING_FOR_REMOTE, interrupts, remoteCalls, lastOf(results), null);
        }
        if (!interrupts.isEmpty()) {
            return new Round(Outcome.WAITING_FOR_USER, interrupts, remoteCalls, lastOf(results), null);
        }
        return new Round(Outcome.ENDED, interrupts, remoteCalls, lastOf(results), null);
    }

    private static Object lastOf(List<Object> values) {
        return values.isEmpty() ? null : values.get(values.size() - 1);
    }

    private static RuntimeError toError(Throwable error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        return RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, message);
    }

    private static RuntimeError toError(Object payload) {
        String message = payload instanceof Map<?, ?> map && map.get("message") != null
                ? String.valueOf(map.get("message")) : "the agent reported an error";
        return RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, message);
    }
}
