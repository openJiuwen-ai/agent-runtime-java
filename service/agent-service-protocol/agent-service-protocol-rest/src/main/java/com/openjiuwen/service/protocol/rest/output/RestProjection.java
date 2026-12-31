/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.output;

import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Select public fields before invoking extensions. Unrecognized agent envelopes are private.
 *
 * @since 0.1.6
 */
public final class RestProjection {
    private static final Set<String> DISPLAY = Set.of("message", "progress");

    private final String agent;
    private final String session;

    public RestProjection(String agent, String session) {
        this.agent = agent;
        this.session = session;
    }

    /**
     * A past execution failure is retained history on GET, not a failure of the new subscription.
     *
     * @param event event to process
     * @return observation event, or {@code null} for a hidden event
     */
    public RestEvent observation(OutputEvent event) {
        if (event.type() == EventType.ERROR || event.type() == EventType.RUN_STATE
                && event.payload() == RunState.FAILED) {
            DisplayContext context = new DisplayContext(agent, session, event.goalId(), event.runId(),
                    event.messageId());
            var error = RestErrors.safe(RuntimeErrorCode.EXECUTION_FAILED);
            return new RestEvent(context, event.sequence(), "error", error.message(),
                    Map.of("code", error.code()));
        }
        return project(event);
    }

    /**
     * Returns null for hidden events. Mandatory interactions must be renderable.
     *
     * @param event event to process
     * @return visible REST event, or {@code null} if filtered out
     */
    public RestEvent project(OutputEvent event) {
        DisplayContext context = new DisplayContext(agent, session, event.goalId(), event.runId(), event.messageId());
        Long cursor = event.isRetained() ? event.sequence() : null;
        Object raw = event.payload();
        return switch (event.type()) {
            case PROGRESS, MESSAGE, CUSTOM -> display(context, event.type(), raw).orElse(null);
            case ARTIFACT -> raw instanceof String text
                    ? new RestEvent(context, cursor, "artifact", text, Map.of()) : null;
            case RESULT -> new RestEvent(context, cursor, "result", raw instanceof String text ? text : "", Map.of());
            case RUN_STATE -> run(context, cursor, RunState.class.cast(raw));
            case ERROR -> throw RestErrors.failure(RuntimeErrorCode.EXECUTION_FAILED);
            case GOAL_STATE -> goal(context, cursor, GoalStateChange.class.cast(raw));
            case INTERACTION_REQUIRED -> question(context, cursor, raw);
            case CLARIFICATION_REQUIRED -> clarify(context, cursor, Clarification.class.cast(raw));
            case REMOTE_CALL -> null;
        };
    }

    private static Optional<RestEvent> display(DisplayContext context, EventType type, Object payload) {
        if (type == EventType.MESSAGE) {
            Optional<String> chunk = OutputEvent.answerChunk(payload);
            if (chunk.isPresent()) {
                return Optional.of(new RestEvent(context, null, "final_answer_chunk", chunk.get(), Map.of()));
            }
        }
        if (type == EventType.PROGRESS && payload instanceof String text) {
            return Optional.of(new RestEvent(context, null, "progress", text, Map.of()));
        }
        if (!(payload instanceof Map<?, ?> outer)) {
            return Optional.empty();
        }
        Map<?, ?> body = outer.get("payload") instanceof Map<?, ?> nested ? nested : outer;
        String name = string(outer, "event", "type");
        if (name == null || "custom".equals(name)) {
            name = string(body, "event", "type");
        }
        if (name == null) {
            return Optional.empty();
        }
        String text = string(body, "content", "text", "message");
        if ("service_lead_out".equals(name) || "service_recommendation".equals(name)) {
            List<String> items = body.get("items") instanceof List<?> list ? list.stream()
                    .filter(String.class::isInstance).map(String.class::cast).filter(s -> !s.isBlank()).toList()
                    : text == null ? List.of() : List.of(text);
            if (items.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new RestEvent(context, null, "service_lead_out", "", Map.of("items", items)));
        }
        if (!DISPLAY.contains(name) && !"final_answer_chunk".equals(name)) {
            return Optional.empty();
        }
        return Optional.of(new RestEvent(context, null, name, Objects.toString(text, ""), Map.of()));
    }

    private static RestEvent run(DisplayContext context, Long cursor, RunState state) {
        if (state == RunState.FAILED) {
            throw RestErrors.failure(RuntimeErrorCode.EXECUTION_FAILED);
        }
        String name = switch (state) {
            case RUNNING -> "run_started";
            case CANCELLED -> "cancelled";
            default -> "end";
        };
        return new RestEvent(context, cursor, name, "", Map.of("status", state.name()));
    }

    private static RestEvent goal(DisplayContext context, Long cursor, GoalStateChange change) {
        if (!Objects.equals(change.goalId(), context.goalId())) {
            throw RestErrors.failure("UNCONFIRMED");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        put(fields, "description", change.description());
        put(fields, "wait_reason", change.waitReason());
        put(fields, "suspend_reason", change.suspendReason());
        put(fields, "outcome", change.outcome());
        put(fields, "close_reason", change.closeReason());
        put(fields, "conclusion", change.conclusion());
        return new RestEvent(context, cursor, "goal_" + change.kind().name().toLowerCase(Locale.ROOT), "", fields);
    }

    private static RestEvent question(DisplayContext context, Long cursor, Object raw) {
        Map<?, ?> map = raw instanceof Map<?, ?> data ? data : Map.of();
        String text = raw instanceof String value ? value : string(map, "message", "question", "content");
        if (text == null || text.isBlank()) {
            throw RestErrors.failure(RuntimeErrorCode.UNSUPPORTED);
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        put(fields, "interaction_id", string(map, "interactionId", "interaction_id"));
        put(fields, "operation_id", string(map, "operationId", "operation_id"));
        Map<?, ?> detail = map.get("context") instanceof Map<?, ?> data ? data : Map.of();
        String interrupt = string(map, "interrupt_id");
        if (interrupt == null) {
            interrupt = string(detail, "interrupt_id");
        }
        put(fields, "interrupt_id", interrupt == null ? string(map, "toolCallId") : interrupt);
        return new RestEvent(context, cursor, "task_input_required", text, fields);
    }

    private static RestEvent clarify(DisplayContext context, Long cursor, Clarification clarification) {
        List<Map<String, String>> choices = clarification.goals().stream().map(choice ->
                Map.of("goal_id", choice.goalId(), "description", Objects.toString(choice.description(), ""))).toList();
        return new RestEvent(context, cursor, "goal_clarification", clarification.question(),
                Map.of("question", clarification.question(), "goals", choices));
    }

    private static void put(Map<String, Object> fields, String key, Object value) {
        if (value != null) {
            fields.put(key, value.toString());
        }
    }

    private static String string(Map<?, ?> map, String... names) {
        return Arrays.stream(names).map(map::get)
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(value -> !value.isBlank())
                .findFirst().orElse(null);
    }
}
