/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the todo snapshot formatter the stream rail sends to the front end, and for the reader
 * that restores a session without a live agent.
 */
class TodoSnapshotTest {
    @TempDir
    Path workspace;

    @Test
    void itemsAreFormattedWithAFallbackActiveForm() {
        List<Map<String, Object>> todos = List.of(item("1", "write tests", "in_progress"), item("2", "ship", "pending"));
        List<Map<String, Object>> formatted = TodoSnapshot.formatTodosForFrontend(todos);
        assertEquals(2, formatted.size());
        assertEquals("write tests", formatted.get(0).get("content"));
        assertEquals("write tests", formatted.get(0).get("activeForm"));
        assertEquals("in_progress", formatted.get(0).get("status"));
    }

    @Test
    void activeFormIsKeptWhenPresent() {
        List<Map<String, Object>> formatted = TodoSnapshot.formatTodosForFrontend(
                List.of(item("1", "write tests", "pending", "Writing tests")));
        assertEquals("Writing tests", formatted.get(0).get("activeForm"));
    }

    @Test
    void emptyOrNullInputYieldsAnEmptyList() {
        assertTrue(TodoSnapshot.formatTodosForFrontend(null).isEmpty());
        assertTrue(TodoSnapshot.formatTodosForFrontend(List.of()).isEmpty());
        assertTrue(TodoSnapshot.formatTodosForFrontend(List.of("not-a-map")).isEmpty());
    }

    @Test
    void aSessionWithoutATodoFileRestoresAnEmptyList() {
        // Present and empty: the frontend clears the panel, which differs from "no snapshot".
        assertEquals(List.of(), TodoSnapshot.loadForFrontend(workspace, "s1").orElseThrow().todos());
    }

    @Test
    void readsTheFileTheTodoToolsWriteAndFormatsItForTheFrontend() throws IOException {
        Path todoFile = workspace.resolve(".todos").resolve("s1").resolve("todo.json");
        Files.createDirectories(todoFile.getParent());
        Files.writeString(todoFile, """
                [
                  {"id": "todo-1", "content": "read", "activeForm": "reading", "description": "R", "status": "COMPLETED"},
                  {"id": "todo-2", "content": "write", "activeForm": "writing", "description": "W", "status": "IN_PROGRESS"},
                  {"id": "todo-3", "content": "dropped", "activeForm": "dropping", "description": "D", "status": "CANCELLED"}
                ]
                """, StandardCharsets.UTF_8);

        List<Map<String, Object>> todos = TodoSnapshot.loadForFrontend(workspace, "s1").orElseThrow().todos();

        assertEquals(2, todos.size());
        assertEquals("todo-1", todos.get(0).get("id"));
        assertEquals("completed", todos.get(0).get("status"));
        assertEquals("writing", todos.get(1).get("activeForm"));
        assertEquals("in_progress", todos.get(1).get("status"));
        // Another session has its own file.
        assertEquals(List.of(), TodoSnapshot.loadForFrontend(workspace, "s2").orElseThrow().todos());
    }

    @Test
    void anUnreadableFileYieldsNoSnapshotSoTheCallerKeepsItsPanel() throws IOException {
        Path todoFile = workspace.resolve(".todos").resolve("s1").resolve("todo.json");
        Files.createDirectories(todoFile.getParent());
        Files.writeString(todoFile, "not json", StandardCharsets.UTF_8);

        assertTrue(TodoSnapshot.loadForFrontend(workspace, "s1").isEmpty());
    }

    @Test
    void anUnsafeSessionIdIsRejectedBeforeTouchingTheDisk() throws IOException {
        Path todoFile = workspace.resolve(".todos").resolve("escape").resolve("todo.json");
        Files.createDirectories(todoFile.getParent());
        Files.writeString(todoFile, "[]", StandardCharsets.UTF_8);

        assertTrue(TodoSnapshot.loadForFrontend(workspace, "../escape").isEmpty());
        assertTrue(TodoSnapshot.loadForFrontend(workspace, "s1/todo.json").isEmpty());
        assertTrue(TodoSnapshot.loadForFrontend(workspace, " ").isEmpty());
    }

    private static Map<String, Object> item(String id, String content, String status, String... activeForm) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("content", content);
        item.put("status", status);
        if (activeForm.length > 0) {
            item.put("activeForm", activeForm[0]);
        }
        return item;
    }
}
