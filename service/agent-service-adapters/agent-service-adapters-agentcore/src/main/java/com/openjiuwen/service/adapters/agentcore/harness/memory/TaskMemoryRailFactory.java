/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.extensions.context_evolver.core.config.Config;
import com.openjiuwen.extensions.context_evolver.service.TaskMemoryService;
import com.openjiuwen.harness.rails.evolution.ContextEvolutionRail;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Builds the Java task/experience-memory rail from the enterprise management configuration.
 *
 * <p>{@code task_memory_config} is distinct from the agent-memory HTTP provider configuration:
 * it controls the task memory service used by the context-evolution rail and experience tools.
 * A missing or disabled row is deliberately a no-op.</p>
 *
 * @since 0.1.0
 */
public final class TaskMemoryRailFactory {
    private static final Object CONFIG_LOCK = new Object();

    private TaskMemoryRailFactory() {
    }

    /**
     * Builds the rail when the management row is enabled.
     *
     * @param config task_memory_config row, may be null
     * @param userId user scope used by the task memory service
     * @return the rail, or an empty optional when disabled/unavailable
     */
    public static Optional<ContextEvolutionRail> create(Map<String, Object> config, String userId) {
        return bundle(config, userId, null).map(TaskMemoryBundle::rail);
    }

    /**
     * Builds a rail and its Python-compatible tools over one task-memory
     * service instance. Both surfaces therefore share the same configured
     * model, embedding and API endpoint.
     *
     * @param config    task_memory_config row, may be null
     * @param userId    request-derived user scope
     * @param workspace task workspace for {@code task-data.json}
     * @return the rail and tools, or an empty optional when disabled/unavailable
     */
    public static Optional<TaskMemoryBundle> bundle(Map<String, Object> config, String userId, Path workspace) {
        Optional<TaskMemoryService> service = createService(config, workspace);
        if (service.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new TaskMemoryBundle(
                new ContextEvolutionRail(
                        userId == null ? "" : userId,
                        service.get(),
                        true,
                        true,
                        "none"),
                TaskMemoryToolProvider.create(service.get(), userId, workspace)));
    }

    private static Optional<TaskMemoryService> createService(Map<String, Object> config, Path workspace) {
        if (config == null || !enabled(config.get("enabled"))) {
            return Optional.empty();
        }
        String llmModel = text(config.get("llm_model"));
        String embeddingModel = text(config.get("embedding_model"));
        String apiKey = text(config.get("api_key"));
        String apiBase = text(config.get("api_base"));
        String retrieval = text(config.get("retrieval_algo"));
        String summary = text(config.get("summary_algo"));
        if (apiKey.isBlank() || llmModel.isBlank() || embeddingModel.isBlank()) {
            return Optional.empty();
        }
        Path anchor = workspace == null
                ? Path.of(System.getProperty("user.home"), ".jiuwenswarm")
                : workspace;
        String configPath = anchor.toAbsolutePath().normalize().resolve("task-memory-config.yaml").toString();
        // The workspace-local task-data.json is the task-memory persistence boundary.
        // Passing an empty persistence type disables Core's cwd-relative JSON fallback,
        // while the explicit config path prevents TaskMemoryService from consulting the
        // process-wide cwd config.yaml.
        String normalizedAnchor = anchor.toAbsolutePath().normalize().toString();
        synchronized (CONFIG_LOCK) {
            Map<String, Object> snapshot = Config.snapshot();
            String previousRoot = System.getProperty("openjiuwen.context_evolver.root");
            try {
                // TaskMemoryService loads Config from the process cwd unless the
                // root is pinned. Pin it to the task workspace and restore the
                // process-wide Config after construction, so one request cannot
                // leak its task-memory configuration into another component.
                System.setProperty("openjiuwen.context_evolver.root", normalizedAnchor);
                return Optional.of(new TaskMemoryService(
                        llmModel.isBlank() ? null : llmModel,
                        embeddingModel.isBlank() ? null : embeddingModel,
                        apiKey,
                        retrieval.isBlank() ? null : retrieval,
                        summary.isBlank() ? null : summary,
                        configPath,
                        "",
                        null,
                        null,
                        19530,
                        null));
            } finally {
                if (previousRoot == null) {
                    System.clearProperty("openjiuwen.context_evolver.root");
                } else {
                    System.setProperty("openjiuwen.context_evolver.root", previousRoot);
                }
                Config.restore(snapshot);
            }
        }
    }

    /**
     * The rail and its tools share one {@link TaskMemoryService}.
     */
    public record TaskMemoryBundle(ContextEvolutionRail rail, List<Tool> tools) {
        public TaskMemoryBundle {
            tools = List.copyOf(tools == null ? List.of() : tools);
        }
    }

    private static boolean enabled(Object value) {
        if (value instanceof Boolean isFlag) {
            return isFlag;
        }
        return value != null && "true".equalsIgnoreCase(String.valueOf(value).strip());
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
