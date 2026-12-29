/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.cron.CronProjectGate;
import com.openjiuwen.runtime.cron.CronTenantIdentity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * Personal-edition cron project gate reading the AgentServer lifecycle state files.
 *
 * <p>The Gateway and AgentServer share the project lifecycle files under
 * {@code agent/lifecycle/resources/project_<id>.json}; a project whose {@code blocked},
 * {@code write_blocked} or {@code deleted} flag is set is archived or being removed and
 * must not schedule, list or run cron jobs.</p>
 *
 * @since 2026-12-25
 */
public final class FileCronProjectGate implements CronProjectGate {
    private static final Logger LOG = LoggerFactory.getLogger(FileCronProjectGate.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final Set<String> DEFAULT_PROJECTS = Set.of("default", "default_code");
    private static final int MAX_PROJECT_ID_LENGTH = 128;

    private final Path resourcesDirectory;
    private final Path projectsFile;

    /**
     * Creates the gate.
     *
     * @param dataDirectory AgentServer data directory, usually {@code ~/.jiuwenswarm}
     */
    public FileCronProjectGate(Path dataDirectory) {
        Path root = dataDirectory.toAbsolutePath().normalize();
        this.resourcesDirectory = root.resolve("agent").resolve("lifecycle").resolve("resources");
        this.projectsFile = root.resolve("profile").resolve("agent").resolve("projects.json");
    }

    @Override
    public boolean isAllowed(String projectId, CronTenantIdentity identity) {
        String id = projectId == null ? "" : projectId.trim();
        if (id.isEmpty() || DEFAULT_PROJECTS.contains(id)) {
            return true;
        }
        if (id.length() > MAX_PROJECT_ID_LENGTH || id.contains("/") || id.contains("\\")
                || id.contains("..")) {
            return true;
        }
        if (isHiddenInRegistry(id)) {
            return false;
        }
        Path stateFile = resourcesDirectory.resolve("project_" + id + ".json");
        if (!Files.isRegularFile(stateFile)) {
            return true;
        }
        try {
            Map<String, Object> state = MAPPER.readValue(
                    Files.readString(stateFile, StandardCharsets.UTF_8), MAP_TYPE);
            boolean isBlocked = Boolean.TRUE.equals(state.get("blocked"))
                    || Boolean.TRUE.equals(state.get("write_blocked"))
                    || Boolean.TRUE.equals(state.get("deleted"));
            return !isBlocked;
        } catch (IOException | RuntimeException exception) {
            LOG.warn("cron project lifecycle state unreadable projectId={} file={}", id, stateFile, exception);
            return false;
        }
    }

    /**
     * Checks the shared project registry: {@code project.remove} soft-deletes a project by setting
     * {@code hidden=true} in {@code projects.json}, which blocks cron execution until restored.
     *
     * @param projectId identifier of the project to look up in the shared registry
     * @return whether the project is soft-deleted in the shared registry
     */
    private boolean isHiddenInRegistry(String projectId) {
        if (!Files.isRegularFile(projectsFile)) {
            return false;
        }
        try {
            Map<String, Object> registry = MAPPER.readValue(
                    Files.readString(projectsFile, StandardCharsets.UTF_8), MAP_TYPE);
            Object rawProjects = registry.get("projects");
            if (!(rawProjects instanceof java.util.List<?> projects)) {
                return false;
            }
            for (Object item : projects) {
                if (item instanceof Map<?, ?> project
                        && projectId.equals(String.valueOf(project.get("project_id")))
                        && Boolean.TRUE.equals(project.get("hidden"))) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException exception) {
            LOG.warn("cron project registry unreadable projectId={} file={}", projectId, projectsFile, exception);
            return false;
        }
    }
}
