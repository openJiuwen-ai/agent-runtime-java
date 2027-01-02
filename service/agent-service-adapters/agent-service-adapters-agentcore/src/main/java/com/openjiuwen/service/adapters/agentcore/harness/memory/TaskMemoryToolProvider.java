/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.extensions.context_evolver.service.AddMemoryRequest;
import com.openjiuwen.extensions.context_evolver.service.TaskMemoryService;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Builds the task/experience-memory tools for one governed agent.
 *
 * <p>The names and business fields mirror Python's
 * {@code jiuwenswarm/agents/harness/common/tools/task_tools.py}. The tools
 * accept no tenant, user, agent or session field: identity belongs to the
 * server request and is never model-controlled.</p>
 *
 * @since 0.1.0
 */
public final class TaskMemoryToolProvider {
    /** Tool name for experience retrieval. */
    public static final String RETRIEVE_TOOL = "experience_retrieve";

    /** Tool name for recording experience. */
    public static final String LEARN_TOOL = "experience_learn";

    /** Tool name for clearing experience data. */
    public static final String CLEAR_TOOL = "experience_clear";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int LOCK_STRIPES = 64;
    private static final ReentrantLock[] FILE_LOCKS = createLocks();

    private TaskMemoryToolProvider() {
    }

    /**
     * Creates the Python-compatible experience tools backed by one existing
     * task-memory service.
     *
     * @param service   the service owned by the task-memory rail
     * @param userId    request-derived user scope used for memory operations
     * @param workspace task workspace containing {@code task-data.json}
     * @return the three tool instances
     */
    public static List<Tool> create(TaskMemoryService service, String userId, Path workspace) {
        Objects.requireNonNull(service, "service");
        String resolvedUser = userId == null || userId.isBlank() ? "main" : userId;
        Path resolvedWorkspace = workspace == null
                ? Path.of(System.getProperty("user.home"), ".jiuwenswarm", "workspace")
                : workspace;
        return List.of(
                new ExperienceRetrieveTool(service, resolvedUser, resolvedWorkspace),
                new ExperienceLearnTool(service, resolvedUser, resolvedWorkspace),
                new ExperienceClearTool(resolvedWorkspace));
    }

    private abstract static class ExperienceTool extends Tool {
        protected ExperienceTool(ToolCard card) {
            super(card);
        }

        @Override
        protected Iterator<Object> streamInternal(Map<String, Object> inputs, Map<String, Object> kwargs)
                throws Exception {
            return List.of(invokeInternal(inputs, kwargs)).iterator();
        }

        /**
         * Returns a required, non-blank input value.
         *
         * @param inputs input map
         * @param key input key
         * @return stripped value
         */
        protected static String requiredText(Map<String, Object> inputs, String key) {
            Object value = inputs == null ? null : inputs.get(key);
            String text = value == null ? "" : String.valueOf(value).trim();
            if (text.isEmpty()) {
                throw new IllegalArgumentException(key + " is required");
            }
            return text;
        }
    }

    private static final class ExperienceRetrieveTool extends ExperienceTool {
        private final TaskMemoryService service;
        private final String userId;
        private final Path workspace;

        private ExperienceRetrieveTool(TaskMemoryService service, String userId, Path workspace) {
            super(new ToolCard(
                    "MultiTenantMemToolProvider_experience_retrieve_" + UUID.randomUUID(),
                    RETRIEVE_TOOL,
                    "Retrieve relevant past task memories and lessons for the current task.",
                    retrieveSchema()));
            this.service = service;
            this.userId = userId;
            this.workspace = workspace;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
            try {
                String query = requiredText(inputs, "query");
                List<Map<String, Object>> isPersisted = loadEntries(workspace);
                Map<String, Object> result = service.retrieve(userId, query)
                        .toCompletableFuture().join();
                List<Map<String, Object>> remote = listOfMaps(result.get("retrieved_memory"));
                List<Map<String, Object>> merged = new ArrayList<>(isPersisted);
                merged.addAll(remote);

                String memoryString = String.valueOf(result.getOrDefault("memory_string", ""));
                if (!isPersisted.isEmpty()) {
                    memoryString = (persistedMemoryString(isPersisted) + "\n\n" + memoryString).trim();
                }
                Map<String, Object> output = new LinkedHashMap<>(result);
                output.put("retrieved_memory", merged);
                output.put("memory_string", memoryString);
                return ToolOutput.success(output);
            } catch (IllegalArgumentException | IllegalStateException | ClassCastException exception) {
                return ToolOutput.failure(message(exception));
            }
        }
    }

    private static final class ExperienceLearnTool extends ExperienceTool {
        private final TaskMemoryService service;
        private final String userId;
        private final Path workspace;

        private ExperienceLearnTool(TaskMemoryService service, String userId, Path workspace) {
            super(new ToolCard(
                    "MultiTenantMemToolProvider_experience_learn_" + UUID.randomUUID(),
                    LEARN_TOOL,
                    "Record a task finding and consolidate it into reusable experience memory.",
                    learnSchema()));
            this.service = service;
            this.userId = userId;
            this.workspace = workspace;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return new LearnOperation(inputs).run();
        }

        private final class LearnOperation {
            private final Map<String, Object> inputs;
            private final LearnAttempt attempt = new LearnAttempt();
            private Map<String, Object> paramsMap;

            private LearnOperation(Map<String, Object> inputs) {
                this.inputs = inputs;
            }

            private Object run() {
                try {
                    return learn();
                } catch (IllegalArgumentException | IllegalStateException | ClassCastException exception) {
                    return failure(exception);
                }
            }

            private Object learn() {
                paramsMap = mapValue(inputs == null ? null : inputs.get("params"));
                if (paramsMap.isEmpty()) {
                    paramsMap = inputs == null ? Map.of() : inputs;
                }
                String content = requiredText(paramsMap, "content");
                Map<String, Object> enriched = new LinkedHashMap<>(paramsMap);
                enriched.put("content", appendToolOutcomes(content, listOfMaps(paramsMap.get("tools_used"))));
                addMemory(enriched);
                appendEntry(workspace, paramsMap, attempt.memoryId);
                attempt.isPersisted = true;
                return finish(content);
            }

            private Object finish(String content) {
                String query = query(paramsMap, content);
                Map<String, Object> summary = summarize(inputs, query);
                mergeSummarizedEntries(workspace, summary, query);
                return ToolOutput.success(output(summary, attempt));
            }

            private void addMemory(Map<String, Object> enriched) {
                try {
                    Map<String, Object> addResult = service.addMemory(
                            userId, toAddMemoryRequest(enriched)).toCompletableFuture().join();
                    attempt.memoryId = String.valueOf(addResult.getOrDefault("memory_id", ""));
                } catch (IllegalArgumentException | IllegalStateException | ClassCastException
                         | java.util.concurrent.CompletionException exception) {
                    attempt.addError = message(exception);
                }
            }

            private Map<String, Object> summarize(Map<String, Object> inputs, String query) {
                List<Map<String, Object>> entries = loadEntries(workspace);
                List<Map<String, Object>> trajectories = entries.stream().map(entry -> {
                    Map<String, Object> trajectory = new LinkedHashMap<>();
                    trajectory.put("query", String.valueOf(entry.getOrDefault("content", "")));
                    trajectory.put("response", String.valueOf(entry.getOrDefault("content", "")));
                    trajectory.put("feedback", feedback(entry.get("tools_used")));
                    return trajectory;
                }).toList();
                String matts = text(inputs == null ? null : inputs.get("matts"));
                return service.summarize(userId, matts.isEmpty() ? "none" : matts, query, trajectories)
                        .toCompletableFuture().join();
            }

            private String query(Map<String, Object> params, String content) {
                String query = text(params.get("query"));
                return query.isEmpty() ? content : query;
            }

            private Map<String, Object> output(
                    Map<String, Object> summary, LearnAttempt attempt) {
                Map<String, Object> output = new LinkedHashMap<>(summary);
                output.put("memory_id", attempt.memoryId.isEmpty() ? null : attempt.memoryId);
                if (attempt.addError != null) {
                    output.put("add_error", attempt.addError);
                }
                return output;
            }

            private Object failure(RuntimeException exception) {
                Map<String, Object> output = new LinkedHashMap<>();
                output.put("status", attempt.isPersisted ? "persisted_only" : "error");
                output.put("memory_id", attempt.memoryId == null || attempt.memoryId.isBlank()
                        ? null : attempt.memoryId);
                if (attempt.addError != null) {
                    output.put("add_error", attempt.addError);
                }
                output.put("error", message(exception));
                return ToolOutput.of(attempt.isPersisted, output, message(exception));
            }
        }

        private static final class LearnAttempt {
            private String memoryId = "";
            private String addError;
            private boolean isPersisted;
        }
    }

    private static final class ExperienceClearTool extends ExperienceTool {
        private final Path workspace;

        private ExperienceClearTool(Path workspace) {
            super(new ToolCard(
                    "MultiTenantMemToolProvider_experience_clear_" + UUID.randomUUID(),
                    CLEAR_TOOL,
                    "Clear all stored task experience entries after explicit user confirmation.",
                    emptySchema()));
            this.workspace = workspace;
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
            try {
                withWorkspaceLock(workspace, () -> {
                    writeData(workspace, emptyData());
                    return Boolean.TRUE;
                });
                Map<String, Object> output = new LinkedHashMap<>();
                output.put("status", "success");
                output.put("message", "task-data.json cleared");
                return ToolOutput.success(output);
            } catch (IllegalArgumentException | IllegalStateException | ClassCastException exception) {
                return ToolOutput.failure(message(exception));
            }
        }
    }

    private static AddMemoryRequest toAddMemoryRequest(Map<String, Object> params) {
        AddMemoryRequest request = new AddMemoryRequest();
        request.setContent(text(params.get("content")));
        optional(params.get("query")).ifPresent(request::setQuery);
        optional(params.get("when_to_use")).ifPresent(request::setWhenToUse);
        optional(params.get("title")).ifPresent(request::setTitle);
        optional(params.get("description")).ifPresent(request::setDescription);
        request.setSection(text(params.get("section")));
        booleanValue(params.get("label")).ifPresent(request::setLabel);
        return request;
    }

    private static Optional<Boolean> booleanValue(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof Boolean isFlag) {
            return Optional.of(isFlag);
        }
        String text = text(value).toLowerCase(java.util.Locale.ROOT);
        return text.isEmpty() ? Optional.empty()
                : Optional.of(List.of("true", "1", "yes", "y").contains(text));
    }

    private static String appendToolOutcomes(String content, List<Map<String, Object>> tools) {
        if (tools.isEmpty()) {
            return content;
        }
        StringBuilder builder = new StringBuilder(content).append("\n\nTool outcomes:\n");
        for (Map<String, Object> tool : tools) {
            String name = text(tool.get("tool"));
            String status = text(tool.get("status"));
            String error = text(tool.get("error"));
            String note = text(tool.get("note"));
            builder.append("  - ").append(name.isEmpty() ? "unknown" : name)
                    .append(": ").append(status.isEmpty() ? "unknown" : status);
            if (!error.isEmpty()) {
                builder.append(" | error: ").append(error);
            }
            if (!note.isEmpty()) {
                builder.append(" | note: ").append(note);
            }
            builder.append('\n');
        }
        return builder.toString().stripTrailing();
    }

    private static String feedback(Object toolsValue) {
        List<Map<String, Object>> tools = listOfMaps(toolsValue);
        if (tools.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (Map<String, Object> tool : tools) {
            if (!builder.isEmpty()) {
                builder.append("; ");
            }
            builder.append(text(tool.get("tool"))).append(':').append(text(tool.get("status")));
            String error = text(tool.get("error"));
            String note = text(tool.get("note"));
            if (!error.isEmpty()) {
                builder.append('(').append(error).append(')');
            }
            if (!note.isEmpty()) {
                builder.append('[').append(note).append(']');
            }
        }
        return builder.toString();
    }

    private static void appendEntry(Path workspace, Map<String, Object> params, String memoryId) {
        withWorkspaceLock(workspace, () -> {
            Map<String, Object> data = loadData(workspace);
            List<Map<String, Object>> entries = listOfMaps(data.get("entries"));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("content", text(params.get("content")));
            entry.put("section", text(params.get("section")).isEmpty() ? "general" : text(params.get("section")));
            entry.put("memory_id", memoryId.isEmpty() ? null : memoryId);
            entry.put("added_at", java.time.Instant.now().toString());
            for (String key : List.of("when_to_use", "title", "description", "query", "tools_used")) {
                if (params.containsKey(key)) {
                    entry.put(key, params.get(key));
                }
            }
            entries.add(entry);
            data.put("entries", entries);
            writeData(workspace, data);
            return null;
        });
    }

    private static void mergeSummarizedEntries(Path workspace, Map<String, Object> summary, String query) {
        List<Map<String, Object>> summarized = summaryEntries(summary);
        if (summarized.isEmpty()) {
            return;
        }
        withWorkspaceLock(workspace, () -> {
            Map<String, Object> data = loadData(workspace);
            List<Map<String, Object>> entries = listOfMaps(data.get("entries"));
            java.util.Set<String> existingIds = new java.util.HashSet<>();
            for (Map<String, Object> existing : entries) {
                String id = text(existing.get("memory_id"));
                if (!id.isEmpty()) {
                    existingIds.add(id);
                }
            }
            for (Map<String, Object> memory : summarized) {
                String id = text(memory.get("memory_id"));
                if (id.isEmpty()) {
                    id = text(memory.get("id"));
                }
                if (!id.isEmpty() && existingIds.contains(id)) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("content", text(memory.get("content")));
                entry.put("section", text(memory.get("section")).isEmpty()
                        ? "general" : text(memory.get("section")));
                entry.put("memory_id", id.isEmpty() ? null : id);
                entry.put("added_at", java.time.Instant.now().toString());
                entry.put("source", "experience_learn");
                entry.put("query", query);
                entries.add(entry);
                if (!id.isEmpty()) {
                    existingIds.add(id);
                }
            }
            data.put("entries", entries);
            writeData(workspace, data);
            return null;
        });
    }

    private static List<Map<String, Object>> loadEntries(Path workspace) {
        Map<String, Object> data = loadData(workspace);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Map<String, Object> entry : listOfMaps(data.get("entries"))) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("id", text(entry.get("memory_id")));
            normalized.put("section", text(entry.get("section")).isEmpty()
                    ? "general" : text(entry.get("section")));
            normalized.put("content", text(entry.get("content")));
            normalized.put("added_at", text(entry.get("added_at")));
            entries.add(normalized);
        }
        return entries;
    }

    private static String persistedMemoryString(List<Map<String, Object>> entries) {
        StringBuilder builder = new StringBuilder();
        for (Map<String, Object> entry : entries) {
            if (!builder.isEmpty()) {
                builder.append("\n\n");
            }
            builder.append('[').append(entry.getOrDefault("id", "")).append("] section=")
                    .append(entry.getOrDefault("section", "general")).append('\n')
                    .append("Content: ").append(entry.getOrDefault("content", ""));
        }
        return builder.toString();
    }

    private static Map<String, Object> loadData(Path workspace) {
        Path path = taskDataPath(workspace);
        if (!Files.exists(path)) {
            return emptyData();
        }
        try {
            Object parsed = JSON.readValue(Files.readString(path, StandardCharsets.UTF_8), Object.class);
            return mapValue(parsed);
        } catch (IOException exception) {
            throw new IllegalStateException("failed to read task-data.json", exception);
        }
    }

    private static void writeData(Path workspace, Map<String, Object> data) {
        Path path = taskDataPath(workspace);
        try {
            Files.createDirectories(path.getParent());
            Path temporary = Files.createTempFile(path.getParent(), "task-data.", ".tmp");
            try {
                Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(data),
                        StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException notAtomic) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("failed to write task-data.json", exception);
        }
    }

    private static <T> T withWorkspaceLock(Path workspace, Supplier<T> action) {
        Path path = taskDataPath(workspace);
        ReentrantLock lock = FILE_LOCKS[Math.floorMod(path.hashCode(), LOCK_STRIPES)];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private static ReentrantLock[] createLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int index = 0; index < locks.length; index++) {
            locks[index] = new ReentrantLock();
        }
        return locks;
    }

    private static Path taskDataPath(Path workspace) {
        return workspace.toAbsolutePath().normalize().resolve("task-data.json");
    }

    private static Map<String, Object> emptyData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("entries", new ArrayList<>());
        return data;
    }

    private static Map<String, Object> mapValue(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        return result;
    }

    private static List<Map<String, Object>> listOfMaps(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                result.add(mapValue(item));
            }
        }
        return result;
    }

    private static List<Map<String, Object>> summaryEntries(Map<String, Object> summary) {
        if (summary == null) {
            return List.of();
        }
        Object value = summary.containsKey("memory") ? summary.get("memory") : summary.get("memories");
        return listOfMaps(value);
    }

    private static Optional<String> optional(Object value) {
        String result = text(value);
        return result.isEmpty() ? Optional.empty() : Optional.of(result);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String message(RuntimeException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank() ? exception.getClass().getSimpleName() : message;
    }

    private static Map<String, Object> retrieveSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", property("string", "The task or question to search experience memory for."));
        return schema(properties, List.of("query"));
    }

    private static Map<String, Object> learnSchema() {
        Map<String, Object> paramsProperties = new LinkedHashMap<>();
        paramsProperties.put("content", property("string", "Finding, rule or insight to preserve."));
        paramsProperties.put("section", property("string", "Experience section, default general."));
        paramsProperties.put("when_to_use", property("string", "When this experience is relevant."));
        paramsProperties.put("title", property("string", "Optional title."));
        paramsProperties.put("description", property("string", "Optional description."));
        paramsProperties.put("query", property("string", "Optional retrieval query."));
        paramsProperties.put("label", property("boolean", "Optional reasoning-bank label."));
        paramsProperties.put("tools_used", property("array", "Tool outcomes observed in this turn."));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", paramsProperties);
        params.put("required", List.of("content"));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("params", params);
        properties.put("matts", property("string", "MaTTS summarization mode, default none."));
        return schema(properties, List.of("params"));
    }

    private static Map<String, Object> emptySchema() {
        return schema(new LinkedHashMap<>(), List.of());
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    private static Map<String, Object> property(String type, String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        return property;
    }
}
