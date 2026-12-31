/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.Map;
import java.util.Optional;

/**
 * One event the runtime emits while it works on a goal or a run.
 *
 * <p>A protocol adapter converts it into its wire representation. The payload is protocol neutral;
 * its shape depends on the event type.
 *
 * @param goalId goal the event belongs to; {@code null} for a run that has no goal
 * @param runId run that produced the event
 * @param messageId message whose processing produced the event; {@code null} when not tied to one
 * @param sequence position of the event within the goal or run; increases by one per event
 * @param type event type
 * @param payload content of the event
 * @since 0.1.6
 */
public record OutputEvent(String goalId, String runId, String messageId, long sequence, EventType type,
        Object payload) {

    public OutputEvent {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        if (type == null) {
            throw new IllegalArgumentException("type is required");
        }
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must not be negative");
        }
    }

    /**
     * Extract formal MESSAGE text without losing whitespace or treating display notices as answers.
     *
     * @param payload message payload to inspect
     * @return answer text including whitespace, or an empty optional for other content
     */
    public static Optional<String> answerChunk(Object payload) {
        if (payload instanceof Map<?, ?> fields && "final_answer_chunk".equals(fields.get("event"))) {
            payload = fields.get("content");
        }
        return payload instanceof String text ? Optional.of(text) : Optional.empty();
    }

    /**
     * Whether the event is retained.
     *
     * @return {@code true} when the event type is a key event
     */
    public boolean isRetained() {
        return type.isRetained();
    }
}
