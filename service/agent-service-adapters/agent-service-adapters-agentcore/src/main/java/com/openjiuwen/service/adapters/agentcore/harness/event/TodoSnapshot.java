/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Task list snapshot helpers for the frontend to restore a session, mirroring
 * {@code jiuwenswarm/common/todo_snapshot.py}.
 *
 * <p>Reads {@code <workspace>/.todos/{session_id}/todo.json} — the file the
 * todo tools of a session write — without requiring a live DeepAgent, and
 * formats items the same way as the stream event rail.
 *
 * @since 0.3.0
 */
public final class TodoSnapshot {
    /** Directory under the agent workspace that holds one {@code todo.json} per session. */
    public static final String TODO_DIRECTORY = ".todos";

    private static final Logger LOG = LoggerFactory.getLogger(TodoSnapshot.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TODO_FILE = "todo.json";

    /** Status values considered "cancelled" — omitted from frontend output. */
    private static final Set<String> CANCELLED_STATUSES = Set.of(
            "cancelled", "canceled", "deleted");

    private TodoSnapshot() {
    }

    /**
     * Resolve the todo directory of a workspace: the directory
     * {@code TodoToolProvider} writes {@code {session_id}/todo.json} into.
     *
     * @param workspaceRoot the workspace an agent of the session works in
     * @return the absolute, normalized todo directory
     */
    public static Path todoRoot(Path workspaceRoot) {
        return workspaceRoot.toAbsolutePath().normalize().resolve(TODO_DIRECTORY);
    }

    /**
     * Read the todo items of one session the way the frontend restores them, the
     * counterpart of {@code load_todo_snapshot_for_frontend}.
     *
     * <p>A session without a todo file yields an empty list so the frontend clears
     * the panel it has; a file that cannot be read yields an empty {@link Optional}
     * so the caller keeps the panel as it is, as the Python kernel does.
     *
     * @param workspaceRoot the workspace the todo tools of the session write into
     * @param sessionId the session whose todo file is read
     * @return the formatted items, or an empty {@link Optional} when the file cannot be read
     */
    public static Optional<List<Map<String, Object>>> loadForFrontend(Path workspaceRoot, String sessionId) {
        Path root = todoRoot(workspaceRoot);
        Optional<Path> file = todoFile(root, sessionId);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        if (!Files.exists(file.get(), LinkOption.NOFOLLOW_LINKS)) {
            return Optional.of(new ArrayList<>());
        }
        try {
            if (Files.isSymbolicLink(file.get()) || !file.get().toRealPath().startsWith(root.toRealPath())) {
                LOG.debug("[TodoSnapshot] todo file of session {} leaves the todo directory", sessionId);
                return Optional.empty();
            }
            List<?> raw = MAPPER.readValue(file.get().toFile(), List.class);
            return Optional.of(formatTodosForFrontend(raw));
        } catch (IOException | IllegalArgumentException error) {
            LOG.debug("[TodoSnapshot] todo file of session {} cannot be read: {}", sessionId, error.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<Path> todoFile(Path root, String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessionId.indexOf('/') >= 0
                || sessionId.indexOf('\\') >= 0 || ".".equals(sessionId) || "..".equals(sessionId)) {
            return Optional.empty();
        }
        Path file = root.resolve(sessionId).resolve(TODO_FILE).normalize();
        return file.startsWith(root) ? Optional.of(file) : Optional.empty();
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
                : String.valueOf(raw).toLowerCase(Locale.ROOT);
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
            String statusStr = String.valueOf(statusRaw).toLowerCase(Locale.ROOT);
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
