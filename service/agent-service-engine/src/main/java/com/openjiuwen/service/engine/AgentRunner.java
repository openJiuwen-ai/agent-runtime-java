/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.InputKind;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RunContext;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.engine.RemoteCallRequest;
import com.openjiuwen.service.spec.output.OutputPublisher;
import com.openjiuwen.service.spec.spi.AgentHandler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Calls an agent once for one input of a goal and sorts what the agent emits into events.
 *
 * <p>The call is blocking; the caller runs it on a thread set aside for that purpose. While the
 * agent emits, the runner turns each chunk into an output event and hands it to the engine. An
 * interrupt through which the agent hands a remote call to the runtime engine, see
 * {@link RemoteCallRequest#ofInterrupt(Map)}, is kept apart from the interrupts that ask the user
 * to answer. The agent is asked to stop when the goal was cancelled.
 *
 * @since 0.1.6
 */
final class AgentRunner {
    private static final int MAX_ANSWER_BYTES = 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger log = LoggerFactory.getLogger(AgentRunner.class);

    private final AgentHandler handler;

    AgentRunner(AgentHandler handler) {
        this.handler = handler;
    }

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

    /**
     * The result of one call to the agent.
     *
     * @param outcome how the call ended
     * @param interrupts the requests for the user to answer that the agent emitted
     * @param remoteCalls the remote calls the agent asked for
     * @param result public answer for a completed call
     * @param error description of a failure
     */
    record Round(Outcome outcome, List<Map<String, Object>> interrupts, List<RemoteCallRequest> remoteCalls,
            String result, RuntimeError error) {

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
        RoundOutput output = new RoundOutput();
        try (DefaultOutputPublisher publisher = new DefaultOutputPublisher(emit, messageId)) {
            RunContext context = contextOf(request);
            handler.streamQuery(request, output.observer(context, goal, publisher, emit, messageId));
        } catch (RuntimeException | Error error) {
            log.warn("Agent call failed goalId={} errorType={}", goal.id(), error.getClass().getSimpleName(), error);
            output.errors.add(toError(error));
        }
        if (output.answer.hasOverflow) {
            output.errors.add(RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, "Answer limit exceeded"));
        }
        return outcomeOf(goal, output.interrupts, output.remoteCalls, output.errors, output.answer);
    }

    private static final class RoundOutput {
        private final List<Map<String, Object>> interrupts = new ArrayList<>();
        private final List<RemoteCallRequest> remoteCalls = new ArrayList<>();
        private final List<RuntimeError> errors = new ArrayList<>();
        private final Answer answer = new Answer();

        private GoalRunObserver observer(RunContext context, GoalRecord goal, OutputPublisher publisher,
                Emitter emit, String messageId) {
            return new GoalRunObserver() {
                @Override
                public RunContext context() {
                    return context;
                }

                @Override
                public Optional<OutputPublisher> outputPublisher() {
                    return Optional.of(publisher);
                }

                @Override
                public void onNext(QueryChunk chunk) {
                    collect(chunk, RoundOutput.this, emit, messageId);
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
                        answer.result = response.getResult();
                    }
                }

                @Override
                public boolean isCancelled() {
                    return goal.isCancelled();
                }
            };
        }
    }

    private static void collect(QueryChunk chunk, RoundOutput output, Emitter emit, String messageId) {
        String type = chunk.getType() == null ? QueryChunk.TYPE_CHUNK : chunk.getType();
        switch (type) {
            case QueryChunk.TYPE_INTERRUPT:
                // An interrupt that hands a remote call to the runtime engine is not a question
                // for the user; what is left asks the user to answer.
                List<Map<String, Object>> questions = new ArrayList<>();
                for (Map<String, Object> interrupt : UserInterrupts.of(chunk.getData())) {
                    Optional<RemoteCallRequest> call = RemoteCallRequest.ofInterrupt(interrupt);
                    if (call.isPresent()) {
                        output.remoteCalls.add(call.get());
                        emit.emit(EventType.REMOTE_CALL, call.get(), messageId);
                    } else {
                        questions.add(interrupt);
                    }
                }
                output.interrupts.addAll(questions);
                break;
            case QueryChunk.TYPE_CHUNK:
                output.answer.chunk(chunk.getData());
                if (output.answer.hasOverflow) {
                    break;
                }
                emit.emit(EventType.MESSAGE, chunk.getData(), messageId);
                break;
            case QueryChunk.TYPE_REMOTE_AGENT_OUTPUT:
                emit.emit(EventType.ARTIFACT, chunk.getData(), messageId);
                break;
            case QueryChunk.TYPE_ERROR:
                output.errors.add(toError(chunk.getData()));
                break;
            case QueryChunk.TYPE_CANCEL:
            default:
                log.debug("Chunk type {} is not turned into an event", type);
                break;
        }
    }

    private static Round outcomeOf(GoalRecord goal, List<Map<String, Object>> interrupts,
            List<RemoteCallRequest> remoteCalls, List<RuntimeError> errors, Answer answer) {
        if (goal.isCancelled()) {
            return new Round(Outcome.CANCELLED, interrupts, remoteCalls, null, null);
        }
        if (!errors.isEmpty()) {
            return new Round(Outcome.FAILED, interrupts, remoteCalls, null, errors.get(errors.size() - 1));
        }
        if (!remoteCalls.isEmpty()) {
            return new Round(Outcome.WAITING_FOR_REMOTE, interrupts, remoteCalls, null, null);
        }
        if (!interrupts.isEmpty()) {
            return new Round(Outcome.WAITING_FOR_USER, interrupts, remoteCalls, null, null);
        }
        return new Round(Outcome.ENDED, interrupts, remoteCalls, answer.value(), null);
    }

    /**
     * Reads what the run is about from the request the engine built.
     *
     * @param request invocation prepared by the engine
     * @return run context reconstructed from request metadata
     */
    private static RunContext contextOf(ServeRequest request) {
        Map<String, Object> metadata = request.getMetadata();
        Trigger trigger = Trigger.valueOf(String.valueOf(metadata.getOrDefault(Requests.KEY_TRIGGER,
                Trigger.USER_INPUT.name())));
        InputKind kind;
        if (trigger == Trigger.CONTROL) {
            kind = InputKind.CONTROL;
        } else if (trigger == Trigger.EXTERNAL_RESULT) {
            kind = InputKind.REMOTE_RESULT;
        } else {
            kind = DefaultRuntimeEngine.INPUT_KIND_MODIFICATION.equals(metadata.get(
                    DefaultRuntimeEngine.KEY_INPUT_KIND))
                    ? InputKind.MODIFICATION : InputKind.INPUT;
        }
        ControlAction control = metadata.get(Requests.KEY_CONTROL) instanceof String action
                ? ControlAction.valueOf(action) : null;
        Map<String, String> results = new LinkedHashMap<>();
        if (metadata.get(Requests.KEY_REMOTE_RESULTS) instanceof Map<?, ?> remote) {
            remote.forEach((key, value) -> results.put(String.valueOf(key), String.valueOf(value)));
        }
        return new RunContext(stringOf(metadata.get(Requests.KEY_GOAL_ID)), stringOf(metadata.get(Requests.KEY_RUN_ID)),
                trigger, kind, control, results);
    }

    private static String stringOf(Object value) {
        return Objects.toString(value, null);
    }

    /**
     * Unwrap known handler envelopes without interpreting already published text as another envelope.
     *
     * @param answer final response supplied by the handler
     * @param chunks answer text already delivered in fragments
     * @return answer text extracted from the handler response
     */
    private static String publicAnswer(Object answer, StringBuilder chunks) {
        Object value = answer;
        for (int depth = 0; depth < 8; depth++) {
            if (value instanceof Map<?, ?> fields) {
                value = fields.containsKey("output") ? fields.get("output") : fields.get("payload");
            } else if (value instanceof String text) {
                if (!text.stripLeading().startsWith("{") || text.contentEquals(chunks)) {
                    return text;
                }
                try {
                    value = JSON.readValue(text, Map.class);
                } catch (JsonProcessingException invalid) {
                    return "";
                }
            } else {
                return "";
            }
        }
        return "";
    }

    /** Retain a complete answer for replay even when a handler only sends text chunks. */
    private static final class Answer {
        private final StringBuilder chunks = new StringBuilder();
        private Object result;
        private int bytes;
        private boolean hasOverflow;

        void chunk(Object data) {
            String text = OutputEvent.answerChunk(data);
            if (text == null) {
                return;
            }
            if (hasOverflow || text.length() > MAX_ANSWER_BYTES - bytes
                    || (bytes += text.getBytes(StandardCharsets.UTF_8).length) > MAX_ANSWER_BYTES) {
                hasOverflow = true;
                return;
            }
            chunks.append(text);
        }

        String value() {
            return result == null || "".equals(result) ? chunks.toString() : publicAnswer(result, chunks);
        }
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
