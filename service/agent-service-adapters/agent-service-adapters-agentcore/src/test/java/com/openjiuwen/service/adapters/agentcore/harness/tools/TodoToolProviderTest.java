/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.tools.TodoItem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the session-scoped todo tools and their path-confined storage.
 */
class TodoToolProviderTest {

    @TempDir
    Path root;

    private Map<String, Tool> tools;

    @BeforeEach
    void setUp() {
        tools = new HarnessToolRegistry().register(new TodoToolProvider())
                .build(new HarnessToolContext(root)).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));
    }

    @Test
    void createThenListReturnsNonTerminalItems() {
        assertEquals(true, invoke("todo_create", session("s1"), Map.of("tasks",
                List.of(Map.of("content", "a", "activeForm", "doing a", "description", "A"),
                        Map.of("content", "b", "activeForm", "doing b", "description", "B")))).get("success"));
        Map<String, Object> list = invoke("todo_list", session("s1"), Map.of());
        assertEquals(true, list.get("success"));
        assertEquals(2, ((List<?>) list.get("data")).size());
    }

    @Test
    void sessionsAreIsolatedOnDisk() {
        invoke("todo_create", session("s1"), Map.of("tasks", List.of(task("only-s1"))));
        invoke("todo_create", session("s2"), Map.of("tasks", List.of(task("only-s2"))));
        assertEquals("only-s1", firstContent(invoke("todo_list", session("s1"), Map.of())));
        assertEquals("only-s2", firstContent(invoke("todo_list", session("s2"), Map.of())));
        assertTrue(Files.exists(root.resolve(".todos/s1/todo.json")));
        assertTrue(Files.exists(root.resolve(".todos/s2/todo.json")));
    }

    @Test
    void missingSessionFallsBackToTheDefaultSession() {
        // ToolSupport.sessionId falls back to "default" when no session is bound; that is the private
        // repository's behaviour and keeps the Python harness tool names compatible.
        invoke("todo_create", Map.of(), Map.of("tasks", List.of(task("anonymous"))));
        assertTrue(Files.exists(root.resolve(".todos/default/todo.json")));
    }

    @Test
    void invalidSessionIdIsReportedAsATodoFailureWithoutTouchingDisk() {
        // Tool functions never throw to the model: an unsafe session id comes back as a structured failure.
        Map<String, Object> result = invoke("todo_create", session("../escape"),
                Map.of("tasks", List.of(task("x"))));
        assertEquals(false, result.get("success"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) result.get("error");
        assertEquals("TODO_INVALID", error.get("code"));
        assertEquals("invalid tool session id", error.get("message"));
        assertFalse(Files.exists(root.resolve(".todos/escape")));
        assertFalse(Files.exists(root.resolve(".todos/../escape")));
    }

    private static Map<String, Object> task(String content) {
        return Map.of("content", content, "activeForm", "doing " + content, "description", content);
    }

    private static String firstContent(Map<String, Object> list) {
        @SuppressWarnings("unchecked")
        List<TodoItem> items = (List<TodoItem>) list.get("data");
        return items.get(0).getContent();
    }

    private Map<String, Object> invoke(String name, Map<String, Object> kwargs, Map<String, Object> input) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) tools.get(name).invoke(input, kwargs);
            return result;
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static Map<String, Object> session(String id) {
        return Map.of("session", (AgentSessionApi) new AgentSessionApi() {
            @Override public String getSessionId() { return id; }
            @Override public Object getState(String key) { return null; }
            @Override public void updateState(Map<String, Object> state) { }
            @Override public void writeStream(Object data) { }
            @Override public Iterator<Object> streamIterator() { return List.of().iterator(); }
        });
    }
}
