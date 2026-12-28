/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.common.security.JsonUtils;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.tools.TodoStorage;
import com.openjiuwen.harness.tools.TodoTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Session-scoped persistent todo tools compatible with the Python harness names.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 *
 * @since 2026-12-21
 */
public final class TodoToolProvider implements HarnessToolProvider {
    @Override
    public String id() {
        return "harness.todo";
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        TodoTool todos = new TodoTool(new SafeTodoStorage(context.workspaceRoot().resolve(".todos")));
        Map<String, Object> taskSchema = new LinkedHashMap<>();
        taskSchema.put("type", "object");
        taskSchema.put("properties", Map.of(
                "id", ToolSupport.stringProperty("Optional stable todo id"),
                "content", ToolSupport.stringProperty("Imperative task description"),
                "activeForm", ToolSupport.stringProperty("Present-progress display text"),
                "description", ToolSupport.stringProperty("Completion criteria")));
        taskSchema.put("required", List.of("content", "activeForm", "description"));
        taskSchema.put("additionalProperties", true);
        return List.of(
                ToolSupport.contextFunction("harness.todo.create", "todo_create",
                        "Replace the current session todo plan with an ordered task list.",
                        ToolSupport.schema(Map.of("tasks", Map.of("type", "array", "minItems", 1,
                                "items", taskSchema, "description", "Todo task objects")),
                                List.of("tasks")),
                        (input, kwargs) -> synchronizedCall(todos,
                                () -> todos.create(ToolSupport.sessionId(kwargs), list(input.get("tasks"))))),
                ToolSupport.contextFunction("harness.todo.list", "todo_list",
                        "List non-terminal todo items for the current session.",
                        ToolSupport.schema(Map.of(), List.of()),
                        (input, kwargs) -> synchronizedCall(todos,
                                () -> todos.list(ToolSupport.sessionId(kwargs)))),
                ToolSupport.contextFunction("harness.todo.get", "todo_get",
                        "Get all todo items or one item by id for the current session.",
                        ToolSupport.schema(Map.of("id", ToolSupport.stringProperty("Optional todo id")), List.of()),
                        (input, kwargs) -> synchronizedCall(todos,
                                () -> todos.get(ToolSupport.sessionId(kwargs), ToolSupport.text(input.get("id"))))),
                ToolSupport.contextFunction("harness.todo.modify", "todo_modify",
                        "Modify the current todo plan using update, append, insert, cancel or delete actions.",
                        ToolSupport.schema(modifyProperties(), List.of("action")),
                        (input, kwargs) -> synchronizedCall(todos,
                                () -> todos.modify(ToolSupport.sessionId(kwargs), input))));
    }

    private static Map<String, Object> modifyProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("action", Map.of("type", "string",
                "enum", List.of("update", "append", "insert_after", "insert_before", "cancel", "delete")));
        properties.put("ids", Map.of("type", "array", "items", Map.of("type", "string")));
        properties.put("todos", Map.of("type", "array", "items", Map.of("type", "object")));
        properties.put("updates", Map.of("type", "array", "items", Map.of("type", "object")));
        properties.put("todo_data", Map.of("type", "object"));
        return properties;
    }

    private static Object synchronizedCall(TodoTool monitor, java.util.function.Supplier<Object> action) {
        synchronized (monitor) {
            try {
                return ToolSupport.result((ToolOutput) action.get());
            } catch (IllegalArgumentException error) {
                return ToolSupport.failure("TODO_INVALID", error.getMessage());
            }
        }
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> values ? values : List.of();
    }

    /** Atomic, path-confined replacement for agent-core's baseline file storage. */
    private static final class SafeTodoStorage implements TodoStorage {
        private final Path root;

        private SafeTodoStorage(Path root) {
            this.root = root.toAbsolutePath().normalize();
            try {
                Files.createDirectories(this.root);
            } catch (IOException error) {
                throw new IllegalArgumentException("cannot create todo root", error);
            }
        }

        @Override
        public List<TodoItem> load(String sessionId) throws IOException {
            Path file = file(sessionId);
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                return new ArrayList<>();
            }
            if (Files.isSymbolicLink(file) || !file.toRealPath().startsWith(root.toRealPath())) {
                throw new IOException("todo path escapes its root");
            }
            Object parsed = JsonUtils.safeJsonLoads(Files.readString(file), new ArrayList<>());
            List<TodoItem> items = new ArrayList<>();
            if (parsed instanceof List<?> list) {
                for (Object entry : list) {
                    if (entry instanceof TodoItem item) {
                        items.add(item);
                    } else if (entry instanceof Map<?, ?> map) {
                        items.add(HarnessJson.MAPPER.convertValue(map, TodoItem.class));
                    }
                }
            }
            return items;
        }

        @Override
        public void save(String sessionId, List<TodoItem> todos) throws IOException {
            Path file = file(sessionId);
            Files.createDirectories(file.getParent());
            if (!file.getParent().toRealPath().startsWith(root.toRealPath()) || Files.isSymbolicLink(file)) {
                throw new IOException("todo path escapes its root");
            }
            Path temporary = Files.createTempFile(file.getParent(), ".todo-", ".tmp");
            try {
                Files.writeString(temporary, String.valueOf(JsonUtils.safeJsonDumps(todos, "[]")));
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }

        @Override
        public void delete(String sessionId) throws IOException {
            Path directory = root.resolve(validatedSessionId(sessionId)).normalize();
            if (!directory.startsWith(root) || !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(directory) || !directory.toRealPath().startsWith(root.toRealPath())) {
                return;
            }
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }

        private Path file(String sessionId) {
            Path file = root.resolve(validatedSessionId(sessionId)).resolve("todo.json").normalize();
            if (!file.startsWith(root)) {
                throw new IllegalArgumentException("todo path escapes its root");
            }
            return file;
        }

        private static String validatedSessionId(String sessionId) {
            // Reuse the same validation used before every provider invocation.
            return ToolSupport.sessionId(Map.of("session", new SessionId(sessionId)));
        }
    }

    private record SessionId(String getSessionId) implements AgentSessionApi {
        @Override
        public String getSessionId() {
            return getSessionId;
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> state) {
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }
    }
}
