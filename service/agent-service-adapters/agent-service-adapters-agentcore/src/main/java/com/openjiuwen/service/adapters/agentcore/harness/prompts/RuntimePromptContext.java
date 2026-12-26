/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import java.nio.file.Path;
import java.util.List;

/**
 * Non-secret, session-scoped values that {@link RuntimePromptRail} injects into the system prompt before each
 * model call.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent/prompt}
 * package.
 *
 * @param sessionId the conversation the model call belongs to
 * @param model the active model name
 * @param availableModels the names of every configured model
 * @param mode the agent mode, {@code agent} in this phase
 * @param workMode the work mode
 * @param language the response language
 * @param channel the channel the request arrived on
 * @param projectDirectory the directory the user's task refers to
 * @param agentWorkspaceDirectory the agent's private working directory
 * @param configurationDirectory the directory that holds the configuration file
 * @param skillsDirectory the directory that holds the skills
 */
public record RuntimePromptContext(
        String sessionId,
        String model,
        List<String> availableModels,
        String mode,
        String workMode,
        String language,
        String channel,
        Path projectDirectory,
        Path agentWorkspaceDirectory,
        Path configurationDirectory,
        Path skillsDirectory) {

    /**
     * Create a runtime context with blank values replaced by their defaults.
     */
    public RuntimePromptContext {
        sessionId = text(sessionId, "unknown");
        model = text(model, "unknown");
        availableModels = availableModels == null ? List.of() : availableModels.stream()
                .filter(value -> value != null && !value.isBlank()).map(String::strip).distinct().toList();
        mode = text(mode, "agent");
        workMode = text(workMode, "work");
        language = text(language, "zh-CN");
        channel = text(channel, "web");
        projectDirectory = normalize(projectDirectory);
        agentWorkspaceDirectory = normalize(agentWorkspaceDirectory);
        configurationDirectory = normalize(configurationDirectory);
        skillsDirectory = normalize(skillsDirectory);
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static Path normalize(Path value) {
        return value == null ? Path.of(".").toAbsolutePath().normalize() : value.toAbsolutePath().normalize();
    }
}
