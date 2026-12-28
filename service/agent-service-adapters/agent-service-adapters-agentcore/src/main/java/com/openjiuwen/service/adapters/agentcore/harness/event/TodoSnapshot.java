/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Todo workspace snapshot helpers for frontend restore, mirroring
 * {@code jiuwenswarm/common/todo_snapshot.py}.
 *
 * <p>Reads {@code ~/.jiuwenswarm-java/agent/workspace/todo/{session_id}/todo.json}
 * without requiring a live DeepAgent, and formats items the same way as the
 * stream event rail.
 *
 * @since 0.3.0
 */
public final class TodoSnapshot {
    private static final Logger LOG = LoggerFactory.getLogger(TodoSnapshot.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Status values considered "cancelled" — omitted from frontend output. */
    private static final Set<String> CANCELLED_STATUSES = Set.of(
            "cancelled", "canceled", "deleted");

    private TodoSnapshot() {
    }

    /**
     * Normalizes a frontend status value to the status used by the todo snapshot.
     *
     * @param raw the status value as the frontend sent it
     * @return the normalized status
     */
    private static String normalizeFrontendStatus(Object raw) {
        if (raw == null) {
            return "pending";
        }
        String key = raw instanceof Enum<?> e ? e.name().toLowerCase()
                : String.valueOf(raw).toLowerCase();
        switch (key) {
            case "pending":
            case "waiting":
                return "pending";
            case "in_progress":
            case "running":
                return "in_progress";
            case "completed":
                return "completed";
            default:
                return "pending";
        }
    }

    /**
     * Format todo items for frontend {@code todo.updated} payload.
     *
     * <p>Accepts raw {@code todo.json} dicts (Map&lt;String, Object&gt;).
     * Cancelled items are omitted; completed items are kept.
     *
     * @param todosData list of todo item maps
     * @return formatted list ready for the frontend
     */
    public static List<Map<String, Object>> formatTodosForFrontend(List<?> todosData) {
        List<Map<String, Object>> formatted = new ArrayList<>();
        if (todosData == null) {
            return formatted;
        }
        for (Object itemObj : todosData) {
            if (itemObj == null) {
                continue;
            }
            if (!(itemObj instanceof Map<?, ?> rawMap)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) rawMap;

            Object statusRaw = item.getOrDefault("status", "pending");
            String statusStr = String.valueOf(statusRaw).toLowerCase();
            if (CANCELLED_STATUSES.contains(statusStr)) {
                continue;
            }

            Object todoId = item.get("id");
            if (todoId == null || String.valueOf(todoId).isEmpty()) {
                continue;
            }

            Object contentObj = item.get("content");
            String content = contentObj instanceof String s ? s : "";

            Object activeFormObj = item.get("activeForm");
            String activeForm = activeFormObj instanceof String s ? s : content;

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", String.valueOf(todoId));
            entry.put("content", content);
            entry.put("activeForm", activeForm);
            entry.put("status", normalizeFrontendStatus(statusRaw));
            formatted.add(entry);
        }
        return formatted;
    }
}
