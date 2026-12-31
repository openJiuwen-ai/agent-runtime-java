/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.output;

import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.RestEvent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One bounded per-call accumulator. Formal results supersede chunks, never concatenate with them.
 *
 * @since 0.1.6
 */
public final class AnswerBuffer {
    /**
     * Maximum accumulated response size in UTF-8 bytes.
     */
    public static final int LIMIT = 1024 * 1024;

    private final List<String> recommendations = new ArrayList<>();
    private final StringBuilder chunks = new StringBuilder();
    private RestEvent last;
    private RestEvent answer;
    private int bytes;
    private int chunkBytes;

    /**
     * Accumulates the next public event for a non-streaming response.
     *
     * @param event event to process
     */
    public void accept(RestEvent event) {
        last = event;
        switch (event.name()) {
            case "final_answer_chunk" -> {
                // Transient fragments are not a completed reply. Bound them separately from RESULT.
                chunkBytes = count(chunkBytes, event.text());
            }
            case "service_lead_out" -> addRecommendations(event);
            case "result", "goal_clarification", "task_input_required", "cancelled" -> {
                bytes = count(bytes, event.text());
                answer = event;
            }
            default -> {
                // Progress and lifecycle events are not answer text.
                return;
            }
        }
    }

    private void addRecommendations(RestEvent event) {
        if (event.fields().get("items") instanceof List<?> values) {
            for (Object item : values) {
                if (item instanceof String text) {
                    bytes = count(bytes, text);
                    recommendations.add(text);
                }
            }
        }
    }

    private static int count(int previousBytes, String text) {
        int bytes = Math.addExact(previousBytes, text.getBytes(StandardCharsets.UTF_8).length + 1);
        if (bytes > LIMIT) {
            throw RestErrors.failure("RESULT_LIMIT");
        }
        return bytes;
    }

    /**
     * Builds the response after the turn ends.
     *
     * @return accumulated reply and any service suggestions
     */
    public CallResult finish() {
        if (answer != null && (!"result".equals(answer.name()) || !answer.text().isEmpty())) {
            return new CallResult(answer, recommendations);
        }
        return unconfirmed();
    }

    /**
     * A partial answer must never be represented as a completed one.
     *
     * @return reply indicating that completion could not be confirmed
     */
    public CallResult unconfirmed() {
        if (last == null || last.context().goalId() == null && last.context().runId() == null) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        return new CallResult(new RestEvent(last.context(), null, "in_progress", "",
                Map.of("status", "UNCONFIRMED")), List.of());
    }

    /**
     * SSE sends a result marker when an identical body was already delivered incrementally.
     *
     * @param event event to process
     * @return event to send with duplicate final text removed
     */
    public RestEvent stream(RestEvent event) {
        if ("run_started".equals(event.name())) {
            reset();
            return event;
        }
        if ("final_answer_chunk".equals(event.name())) {
            bytes = count(bytes, event.text());
            chunks.append(event.text());
            return event;
        }
        if ("result".equals(event.name())) {
            boolean isAlreadySent = !chunks.isEmpty() && event.text().contentEquals(chunks);
            reset();
            return isAlreadySent ? event.withText("") : event;
        }
        return event;
    }

    private void reset() {
        bytes = 0;
        chunks.setLength(0);
    }
}
