/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable construction context shared by the harness tool providers.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package,
 * where it is named {@code SwarmToolContext}. The private repository also carries an external-script runner,
 * an installation root and bindings for the cron, browser, team and multimodal runtimes. None of the tools of
 * this phase read them, so they are not migrated.
 *
 * @param workspaceRoot the directory the file tools may read and write
 * @param environment the process environment the web tools read their configuration from
 * @param commandRuntime the owner of the command tool's processes, {@code null} leaves the command tool out
 */
public record HarnessToolContext(Path workspaceRoot, Map<String, String> environment,
        ManagedCommandRuntime commandRuntime) {

    /**
     * Create a context from the workspace layout and the process environment, without a command runtime.
     *
     * @param workspaceRoot the workspace directory
     */
    public HarnessToolContext(Path workspaceRoot) {
        this(workspaceRoot, System.getenv(), null);
    }

    /**
     * Create a context for a workspace.
     *
     * @param workspaceRoot the workspace directory, required
     * @param environment the process environment, {@code null} means none
     * @param commandRuntime the command process owner, {@code null} leaves the command tool out
     * @throws IllegalArgumentException when the workspace root is missing
     */
    public HarnessToolContext {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot is required");
        workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        environment = environment == null ? Map.of() : Map.copyOf(environment);
    }

    /**
     * Return a copy of this context bound to one command runtime.
     *
     * @param runtime the command process owner of one agent
     * @return the bound context
     */
    public HarnessToolContext withCommandRuntime(ManagedCommandRuntime runtime) {
        return new HarnessToolContext(workspaceRoot, environment, runtime);
    }
}
