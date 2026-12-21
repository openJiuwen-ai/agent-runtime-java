/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.output;

import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.PublicContent;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.spi.RestOutputCustomizer;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Select public fields before invoking extensions. Unrecognized agent envelopes are private. */
public final class RestProjection {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> DISPLAY = Set.of("message", "progress", "final_answer_chunk", "todolist_start",
            "todolist_item", "todolist_end", "todo_start", "todo_end", "todo_skipped", "todo_blocked");
    private final String agent;
    private final String session;
    private final List<RestOutputCustomizer> customizers;

    public RestProjection(String agent, String session, List<RestOutputCustomizer> customizers) {
        this.agent = agent;
        this.session = session;
        this.customizers = List.copyOf(customizers);
    }

    /** A past execution failure is retained history on GET, not a failure of the new subscription. */
    public Optional<RestEvent> observation(OutputEvent event) {
        if (event.type() == EventType.ERROR || event.type() == EventType.RUN_STATE && event.payload() == RunState.FAILED) {
            DisplayContext context = new DisplayContext(agent, session, event.goalId(), event.runId(), event.messageId());
            var error = RestErrors.safe(RuntimeErrorCode.EXECUTION_FAILED);
            return Optional.of(new RestEvent(context, event.sequence(), "error", error.message(),
                    Map.of("code", error.code())));
        }
        return project(event);
    }

    /** Returns only a safe representation. Mandatory interactions must be renderable. */
    public Optional<RestEvent> project(OutputEvent event) {
        DisplayContext context = new DisplayContext(agent, session, event.goalId(), event.runId(), event.messageId());
        Long cursor = event.isRetained() ? event.sequence() : null;
        Object raw = event.payload();
        RestEvent value = switch (event.type()) {
            case PROGRESS, MESSAGE, CUSTOM -> display(context, event.type(), raw);
            case ARTIFACT -> raw instanceof String text
                    ? new RestEvent(context, cursor, "artifact", text, Map.of()) : null;
            case RESULT -> new RestEvent(context, cursor, "result", answerOf(raw), Map.of());
            case RUN_STATE -> run(context, cursor, (RunState) raw);
            case ERROR -> throw RestErrors.failure(RuntimeErrorCode.EXECUTION_FAILED);
            case GOAL_STATE -> goal(context, cursor, (GoalStateChange) raw);
            case INTERACTION_REQUIRED -> question(context, cursor, raw);
            case CLARIFICATION_REQUIRED -> clarify(context, cursor, (Clarification) raw);
            case REMOTE_CALL -> null;
        };
        if (value == null || value.text().isEmpty() || !DISPLAY.contains(value.name())) {
            return Optional.ofNullable(value);
        }
        PublicContent content = new PublicContent(event.type(), value.text());
        boolean optional = "progress".equals(value.name());
        for (RestOutputCustomizer customizer : customizers) {
            Optional<PublicContent> updated = customizer.customize(context, content);
            if (optional && updated.isEmpty()) {
                return Optional.empty();
            }
            if (updated.isPresent() && updated.get().type() == content.type()
                    && updated.get().text() != null && !updated.get().text().isBlank()) {
                content = updated.get();
            }
        }
        return Optional.of(value.withText(content.text()));
    }

    private static RestEvent display(DisplayContext context, EventType type, Object payload) {
        if (payload instanceof String text && type != EventType.CUSTOM) {
            return new RestEvent(context, null, type == EventType.PROGRESS ? "progress" : "final_answer_chunk",
                    text, Map.of());
        }
        if (!(payload instanceof Map<?, ?> outer)) {
            return null;
        }
        Map<?, ?> body = outer.get("payload") instanceof Map<?, ?> nested ? nested : outer;
        String name = string(outer, "event", "type");
        if (name == null || "custom".equals(name)) {
            name = string(body, "event", "type");
        }
        if (name == null) {
            return null;
        }
        String text = string(body, "content", "text", "message");
        if ("service_lead_out".equals(name) || "service_recommendation".equals(name)) {
            List<String> items = body.get("items") instanceof List<?> list ? list.stream()
                    .filter(String.class::isInstance).map(String.class::cast).filter(s -> !s.isBlank()).toList()
                    : text == null ? List.of() : List.of(text);
            return items.isEmpty() ? null : new RestEvent(context, null, "service_lead_out", "",
                    Map.of("items", items));
        }
        if (!DISPLAY.contains(name)) {
            return null;
        }
        // A public todo delta needs its identifier and status. Never forward the whole agent envelope.
        Map<String, Object> fields = Map.of();
        if (name.startsWith("todo") && body.get("data") instanceof Map<?, ?> data) {
            Map<String, Object> item = new LinkedHashMap<>();
            for (String key : List.of("id", "scope_id", "parent_id", "view", "status", "content")) {
                if (data.get(key) instanceof String value) {
                    item.put(key, value);
                }
            }
            if (!item.isEmpty()) {
                fields = Map.of("data", Map.copyOf(item));
            }
        }
        return new RestEvent(context, null, name, Objects.toString(text, ""), fields);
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
        String kind = string(map, "stage_kind");
        put(fields, "stage_kind", kind == null ? string(detail, "stage_kind") : kind);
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
        for (String name : names) {
            if (map.get(name) instanceof String text && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    /** Only unwrap known answer containers. Never search other fields for strings to expose. */
    static String answerOf(Object raw) {
        Object value = raw;
        for (int i = 0; i < 8; i++) {
            if (value instanceof Map<?, ?> map) {
                value = map.containsKey("output") ? map.get("output") : map.get("payload");
            } else if (value instanceof String text) {
                if (!text.stripLeading().startsWith("{")) {
                    return text;
                }
                try {
                    JsonNode object = JSON.readTree(text);
                    if (!object.path("output").isTextual()) {
                        return "";
                    }
                    value = object.get("output").textValue();
                } catch (IOException ignored) {
                    return text;
                }
            } else {
                return "";
            }
        }
        return "";
    }
}
