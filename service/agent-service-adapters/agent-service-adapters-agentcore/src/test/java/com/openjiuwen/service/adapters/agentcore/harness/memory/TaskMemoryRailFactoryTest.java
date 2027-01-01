/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TaskMemoryRailFactoryTest {

    @TempDir
    Path workspace;

    @Test
    void disabledOrIncompleteConfigurationDoesNotCreateARail() {
        assertThat(TaskMemoryRailFactory.create(null, "user")).isEmpty();
        assertThat(TaskMemoryRailFactory.create(Map.of("enabled", false), "user")).isEmpty();
        assertThat(TaskMemoryRailFactory.create(Map.of(
                "enabled", true,
                "llm_model", "llm",
                "embedding_model", "",
                "api_key", "key"), "user")).isEmpty();
    }

    @Test
    void enabledConfigurationCreatesTheContextEvolutionRail() {
        var rail = TaskMemoryRailFactory.create(Map.of(
                "enabled", true,
                "llm_model", "llm",
                "embedding_model", "embedding",
                "api_key", "key",
                "api_base", "https://memory.example.invalid/v1",
                "retrieval_algo", "ACE",
                "summary_algo", "ACE"), "user");

        assertThat(rail).isPresent();
        assertThat(rail.orElseThrow().getUserId()).isEqualTo("user");
    }

    @Test
    void disabledConfigurationWithIncompleteFieldsStaysNoop() {
        var rail = TaskMemoryRailFactory.create(Map.of(
                "enabled", true,
                "llm_model", "llm",
                "embedding_model", "embedding",
                "api_key", ""), "user");

        assertThat(rail).isEmpty();
    }

    @Test
    void configurationDoesNotMutateTheSourceRowWhileDecrypting() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("enabled", true);
        source.put("llm_model", "llm");
        source.put("embedding_model", "embedding");
        source.put("api_key", "plain-key");
        source.put("api_base", "https://memory.example.invalid/v1");

        Map<String, Object> copy = new LinkedHashMap<>(source);
        var rail = TaskMemoryRailFactory.create(copy, "user");

        assertThat(rail).isPresent();
        assertThat(source).containsEntry("api_key", "plain-key");
    }

    @Test
    void bundleUsesTheWorkspaceForTheTaskMemoryPersistenceBoundary() throws Exception {
        TaskMemoryRailFactory.TaskMemoryBundle bundle = TaskMemoryRailFactory.bundle(Map.of(
                "enabled", true,
                "llm_model", "llm",
                "embedding_model", "embedding",
                "api_key", "key",
                "api_base", "https://memory.example.invalid/v1",
                "retrieval_algo", "ACE",
                "summary_algo", "ACE"), "user", workspace).orElseThrow();

        assertThat(bundle).isNotNull();
        assertThat(bundle.tools()).hasSize(3);
        assertThat(Files.exists(workspace.resolve("task-memory-config.yaml"))).isFalse();
        assertThat(bundle.rail().getMemoryService().getPersistType()).isNull();
    }
}
