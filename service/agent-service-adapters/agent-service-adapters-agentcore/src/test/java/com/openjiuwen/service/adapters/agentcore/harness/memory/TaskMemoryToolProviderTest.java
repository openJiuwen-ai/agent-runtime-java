/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.tools.ToolOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TaskMemoryToolProviderTest {

    @TempDir
    Path workspace;

    @Test
    void createsTheThreeStableToolsAndRejectsMissingQuery() throws Exception {
        List<Tool> tools = TaskMemoryToolProvider.create(
                new TaskMemoryTestService(), "tenant-user", workspace);

        assertThat(tools).extracting(tool -> tool.getCard().getName())
                .containsExactly("experience_retrieve", "experience_learn", "experience_clear");
        assertThat(tools.get(0).getCard().getInputParams())
                .containsKey("properties")
                .doesNotContainKey("tenant_id");

        ToolOutput output = (ToolOutput) tools.get(0).invoke(Map.of());
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("query is required");
    }

    @Test
    void learnPersistsTaskDataAndRetrieveReturnsIt() throws Exception {
        List<Tool> tools = TaskMemoryToolProvider.create(
                new TaskMemoryTestService(), "tenant-user", workspace);
        Tool learn = tools.get(1);
        Tool retrieve = tools.get(0);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "Always verify the tenant scope before a memory call.");
        params.put("section", "security");
        params.put("query", "tenant memory");
        params.put("tools_used", List.of(Map.of(
                "tool", "memory_search",
                "status", "success")));

        ToolOutput learned = (ToolOutput) learn.invoke(Map.of("params", params));
        assertThat(learned.isSuccess()).isTrue();
        assertThat(Files.exists(workspace.resolve("task-data.json"))).isTrue();

        ToolOutput retrieved = (ToolOutput) retrieve.invoke(Map.of("query", "tenant"));
        assertThat(retrieved.isSuccess()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) retrieved.getData();
        assertThat((List<?>) data.get("retrieved_memory")).isNotEmpty();
        assertThat(String.valueOf(data.get("memory_string")))
                .contains("tenant scope");
    }

    @Test
    void clearRemovesPersistedEntriesOnly() throws Exception {
        Files.writeString(workspace.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("task-data.json"),
                "{\"entries\":[{\"content\":\"old\"}]}", StandardCharsets.UTF_8);
        List<Tool> tools = TaskMemoryToolProvider.create(
                new TaskMemoryTestService(), "tenant-user", workspace);

        ToolOutput output = (ToolOutput) tools.get(2).invoke(Map.of());

        assertThat(output.isSuccess()).isTrue();
        assertThat(Files.readString(workspace.resolve("task-data.json"), StandardCharsets.UTF_8))
                .contains("\"entries\"").doesNotContain("old");
        assertThat(Files.readString(workspace.resolve("keep.txt"), StandardCharsets.UTF_8))
                .isEqualTo("keep");
    }

    @Test
    void summarizeResultEntriesAreMergedBackIntoTaskData() throws Exception {
        List<Tool> tools = TaskMemoryToolProvider.create(
                new TaskMemoryTestService(), "tenant-user", workspace);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "Keep tenant scopes isolated.");

        ToolOutput learned = (ToolOutput) tools.get(1).invoke(Map.of("params", params));

        assertThat(learned.isSuccess()).isTrue();
        String persisted = Files.readString(workspace.resolve("task-data.json"), StandardCharsets.UTF_8);
        assertThat(persisted).contains("summarized memory").contains("summary-memory-id");
    }

    private static final class TaskMemoryTestService extends com.openjiuwen.extensions.context_evolver.service.TaskMemoryService {
        @Override
        public java.util.concurrent.CompletableFuture<Map<String, Object>> retrieve(String userId, String query) {
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of(
                    "status", "success",
                    "memory_string", "",
                    "retrieved_memory", List.of()));
        }

        @Override
        public java.util.concurrent.CompletableFuture<Map<String, Object>> addMemory(
                String userId,
                com.openjiuwen.extensions.context_evolver.service.AddMemoryRequest request) {
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of(
                    "status", "success",
                    "memory_id", "test-memory-id"));
        }

        @Override
        public java.util.concurrent.CompletableFuture<Map<String, Object>> summarize(
                String userId,
                String matts,
                String query,
                List<?> trajectories) {
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of(
                    "status", "success",
                    "summary", "test summary",
                    "memory", List.of(Map.of(
                            "id", "summary-memory-id",
                            "content", "summarized memory",
                            "section", "general"))));
        }
    }
}
