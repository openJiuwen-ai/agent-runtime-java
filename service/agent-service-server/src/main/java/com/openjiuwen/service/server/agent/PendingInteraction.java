/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.ChunkEventMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An execution paused on a tool approval.
 *
 * <p>The handler keeps one of these per session while the gateway relays the question to the user. It is
 * memory-only and lost on restart, by design: an approval that was pending when the process died cannot be
 * resumed and the user has to ask again (use case S10).
 *
 * @param requestId request that paused
 * @param toolCallIds tool calls the answer applies to
 * @param toolName tool the user is asked about
 * @param message question shown to the user
 * @since 2026-12-18
 */
public record PendingInteraction(String requestId, List<String> toolCallIds, String toolName, String message) {

    private static final String DEFAULT_TOOL_NAME = "tool";

    /** Freezes the ids and applies the defaults. */
    public PendingInteraction {
        toolCallIds = toolCallIds == null ? List.of() : List.copyOf(toolCallIds);
        toolName = defaultText(toolName, DEFAULT_TOOL_NAME);
        message = defaultText(message, "Permission approval required for tool: " + toolName);
    }

    /**
     * Derives the interaction from the interrupt data and the events seen so far.
     *
     * @param value interrupt data of the execution
     * @param mapper the mapper that recorded the visible events of the request
     * @param requestId request that paused
     * @return the interaction
     */
    public static PendingInteraction from(Object value, ChunkEventMapper mapper, String requestId) {
        List<String> ids = new ArrayList<>();
        collect(value, ids, "toolCallId", "tool_call_id");
        mapper.toolEvents().stream().map(event -> text(event.get("tool_call_id")))
                .filter(id -> !id.isBlank()).reduce((first, second) -> second).ifPresent(ids::add);
        if (ids.isEmpty()) {
            ids.add(requestId + ":tool");
        }
        String tool = find(value, "toolName", "tool_name");
        if (tool.isBlank()) {
            tool = mapper.toolEvents().stream().map(event -> text(event.get("tool_name")))
                    .filter(name -> !name.isBlank()).reduce((first, second) -> second).orElse(DEFAULT_TOOL_NAME);
        }
        return new PendingInteraction(requestId, ids.stream().distinct().toList(), tool, find(value, "message"));
    }

    /**
     * The visible event that asks the user. The dispatcher parks it as the pending approval of the session.
     *
     * @return the ask-user-question event
     */
    public Map<String, Object> visibleEvent() {
        Map<String, Object> optionApprove = new LinkedHashMap<>();
        optionApprove.put("label", "允许");
        optionApprove.put("value", "approve");
        optionApprove.put("description", "执行这一次工具调用");
        Map<String, Object> optionReject = new LinkedHashMap<>();
        optionReject.put("label", "拒绝");
        optionReject.put("value", "reject");
        optionReject.put("description", "拒绝这一次工具调用");
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("header", "工具权限");
        question.put("question", message);
        question.put("options", List.of(optionApprove, optionReject));
        question.put("multi_select", false);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.ask_user_question");
        event.put("source", "permission_interrupt");
        event.put("questions", List.of(question));
        event.put("tool_name", toolName);
        event.put("tool_call_ids", toolCallIds);
        return event;
    }

    private static void collect(Object value, List<String> destination, String... keys) {
        if (value instanceof Map<?, ?> map) {
            for (String key : keys) {
                String found = text(map.get(key));
                if (!found.isBlank()) {
                    destination.add(found);
                }
            }
            map.values().forEach(child -> collect(child, destination, keys));
        } else if (value instanceof Iterable<?> values) {
            values.forEach(child -> collect(child, destination, keys));
        }
    }

    private static String find(Object value, String... keys) {
        if (value instanceof Map<?, ?> map) {
            for (String key : keys) {
                String direct = text(map.get(key));
                if (!direct.isBlank()) {
                    return direct;
                }
            }
            for (Object child : map.values()) {
                String nested = find(child, keys);
                if (!nested.isBlank()) {
                    return nested;
                }
            }
        } else if (value instanceof Iterable<?> values) {
            for (Object child : values) {
                String nested = find(child, keys);
                if (!nested.isBlank()) {
                    return nested;
                }
            }
        }
        return "";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String defaultText(Object value, String fallback) {
        String normalized = text(value);
        return normalized.isEmpty() ? fallback : normalized;
    }
}
