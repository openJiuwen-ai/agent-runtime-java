/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.customrest;

import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutboundFrame;
import com.openjiuwen.service.spec.engine.OutboundResponse;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.ProtocolAdapter;
import com.openjiuwen.service.spec.engine.RunResult;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeError;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/** Encodes REST responses, including applications that supply their own protocol adapter. */
public final class RestResponses {
    private final ProtocolAdapter protocol;

    public RestResponses(ProtocolAdapter protocol) {
        this.protocol = protocol;
    }

    /** A subscription has no input message and therefore no control receipt. */
    public Flux<OutboundFrame> frames(String agentId, String conversationId, InboundMessage message,
            Flux<OutputEvent> events) {
        return protocol instanceof CustomRestProtocolAdapter rest
                ? rest.frames(agentId, conversationId,
                        message == null ? null : CustomRestProtocolAdapter.controlReceiptOf(message), events)
                : protocol.encodeStream(events);
    }

    /** Keep only the fields needed for the final response, even for long streaming runs. */
    public Mono<OutboundResponse> answer(String agentId, String conversationId, InboundMessage message,
            Flux<OutputEvent> events) {
        return events.collect(Answer::new, Answer::accept).map(answer -> {
            if (!(protocol instanceof CustomRestProtocolAdapter rest)) {
                if (answer.lastError != null && answer.lastError.payload() instanceof RuntimeError error) {
                    return protocol.encodeError(error);
                }
                OutputEvent last = answer.last;
                return protocol.encodeResult(new RunResult(last == null ? message.messageId() : last.runId(),
                        last == null ? null : last.goalId(), RunState.ENDED,
                        answer.result == null ? answer.text : answer.result.payload(), null));
            }
            if (answer.failure != null && !answer.hasOutput) {
                return rest.encodeError(answer.failure);
            }
            if (answer.clarification != null) {
                return rest.encodeClarification(agentId, conversationId, (Clarification) answer.clarification.payload());
            }
            if (answer.question != null && !(answer.question.payload() instanceof Map<?, ?> ask
                    && ask.containsKey("operationId"))) {
                return rest.encodeQuestion(agentId, conversationId, answer.goalId, answer.question.payload());
            }
            return rest.encodeText(agentId, conversationId, answer.goalId, answer.text, answer.question == null
                    ? CustomRestProtocolAdapter.controlReceiptOf(message)
                    : Map.of("event", CustomRestProtocolAdapter.EVENT_TASK_INPUT_REQUIRED));
        });
    }

    private static final class Answer {
        private OutputEvent last;
        private OutputEvent lastError;
        private OutputEvent result;
        private OutputEvent question;
        private OutputEvent clarification;
        private RuntimeError failure;
        private String goalId;
        private String text = "";
        private boolean hasOutput;

        private void accept(OutputEvent event) {
            last = event;
            if (event.goalId() != null) {
                goalId = event.goalId();
            }
            Object payload = event.payload();
            switch (event.type()) {
                case ERROR -> {
                    lastError = event;
                    if (failure == null && payload instanceof RuntimeError error) {
                        failure = error;
                    }
                }
                case CLARIFICATION_REQUIRED -> clarification = event;
                case INTERACTION_REQUIRED -> {
                    question = event;
                    if (payload instanceof Map<?, ?> ask) {
                        Object value = ask.containsKey("question") ? ask.get("question") : ask.get("message");
                        text = value == null ? "需要您的确认" : value.toString();
                    }
                }
                case RESULT -> {
                    hasOutput = true;
                    result = event;
                    text = CustomRestProtocolAdapter.answerOf(payload);
                }
                case MESSAGE -> {
                    hasOutput = true;
                    if (payload instanceof Map<?, ?> raw && raw.get("payload") instanceof Map<?, ?> frame
                            && "final_answer_chunk".equals(frame.get("event")) && frame.get("content") != null) {
                        text = CustomRestProtocolAdapter.answerOf(String.valueOf(frame.get("content")));
                    }
                }
                default -> {
                    // Progress and lifecycle events do not replace an answer.
                }
            }
        }
    }
}
