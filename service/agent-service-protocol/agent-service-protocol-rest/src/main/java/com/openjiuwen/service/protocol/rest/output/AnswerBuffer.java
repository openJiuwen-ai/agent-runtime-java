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

/** One bounded per-call accumulator. Formal results supersede chunks, never concatenate with them. */
public final class AnswerBuffer {
    public static final int LIMIT = 1024 * 1024;
    private final List<String> recommendations = new ArrayList<>();
    private final StringBuilder chunks = new StringBuilder();
    private RestEvent last;
    private RestEvent answer;
    private int bytes;

    public void accept(RestEvent event) {
        last = event;
        count(event.text());
        switch (event.name()) {
            case "final_answer_chunk" -> chunks.append(event.text());
            case "service_lead_out" -> {
                if (event.fields().get("items") instanceof List<?> values) {
                    for (Object item : values) {
                        if (item instanceof String text) {
                            count(text);
                            recommendations.add(text);
                        }
                    }
                }
            }
            case "result", "goal_clarification", "task_input_required", "cancelled" -> answer = event;
            default -> {
                // Progress and lifecycle events are not answer text.
            }
        }
    }

    private void count(String text) {
        bytes = Math.addExact(bytes, text.getBytes(StandardCharsets.UTF_8).length + 1);
        if (bytes > LIMIT) {
            throw RestErrors.failure("RESULT_LIMIT");
        }
    }

    public CallResult finish() {
        if (answer != null && (!"result".equals(answer.name()) || !answer.text().isEmpty())) {
            return new CallResult(answer, recommendations);
        }
        if (!chunks.isEmpty()) {
            return new CallResult(new RestEvent(last.context(), null, "result", chunks.toString(), Map.of()),
                    recommendations);
        }
        return unconfirmed();
    }

    /** A partial answer must never be represented as a completed one. */
    public CallResult unconfirmed() {
        if (last == null || last.context().goalId() == null && last.context().runId() == null) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        return new CallResult(new RestEvent(last.context(), null, "in_progress", "",
                Map.of("status", "UNCONFIRMED")), List.of());
    }

    /** SSE sends a result marker when an identical body was already delivered incrementally. */
    public RestEvent stream(RestEvent event) {
        if ("run_started".equals(event.name())) {
            reset();
        } else if ("final_answer_chunk".equals(event.name())) {
            count(event.text());
            chunks.append(event.text());
        } else if ("result".equals(event.name())) {
            boolean sent = !chunks.isEmpty() && event.text().contentEquals(chunks);
            reset();
            return sent ? event.withText("") : event;
        }
        return event;
    }

    private void reset() {
        bytes = 0;
        chunks.setLength(0);
    }
}
