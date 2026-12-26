/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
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

    /**
     * Freezes the ids and applies the defaults.
     *
     * @param requestId the identifier of the request that paused
     * @param toolCallIds the identifiers of the tool calls that wait for the user
     * @param toolName the name of the tool that asked
     * @param message the message that is shown to the user
     */
    public PendingInteraction(final String requestId, final List<String> toolCallIds, final String toolName,
            final String message) {
        List<String> frozenIds = toolCallIds == null ? List.of() : List.copyOf(toolCallIds);
        String resolvedToolName = defaultText(toolName, DEFAULT_TOOL_NAME);
        this.requestId = requestId;
        this.toolCallIds = frozenIds;
        this.toolName = resolvedToolName;
        this.message = defaultText(message, "Permission approval required for tool: " + resolvedToolName);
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
        return visibleEvent(false);
    }

    /**
     * The visible event that asks the user, with the choices of the edition.
     *
     * <p>The options carry the four actions of the reference implementation as their {@code value}, in its
     * vocabulary: {@code allow_once}, {@code session_allow}, {@code always_allow} and {@code reject}. The
     * front end sends the value back unchanged, so a value that differs from the vocabulary would not be
     * recognized and would count as a rejection. The enterprise edition leaves {@code always_allow} out, the
     * way the reference implementation does: a decision for every conversation is not stored there.</p>
     *
     * @param isEnterprise whether the session belongs to the enterprise edition
     * @return the ask-user-question event
     */
    public Map<String, Object> visibleEvent(boolean isEnterprise) {
        List<Map<String, Object>> options = new ArrayList<>();
        options.add(option(HarnessPermissionRail.ALLOW_ONCE, "本次允许", "仅本次授权执行"));
        options.add(option(HarnessPermissionRail.SESSION_ALLOW, "会话内记住", "本次会话内自动放行同类操作"));
        if (!isEnterprise) {
            options.add(option(HarnessPermissionRail.ALWAYS_ALLOW, "永久记住", "写回磁盘，所有会话均自动放行"));
        }
        options.add(option(HarnessPermissionRail.REJECT, "拒绝", "拒绝执行此工具"));
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("header", "工具权限");
        question.put("question", message);
        question.put("options", options);
        question.put("multi_select", false);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.ask_user_question");
        event.put("source", "permission_interrupt");
        event.put("questions", List.of(question));
        event.put("tool_name", toolName);
        event.put("tool_call_ids", toolCallIds);
        return event;
    }

    private static Map<String, Object> option(String value, String label, String description) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("value", value);
        option.put("label", label);
        option.put("description", description);
        return option;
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
