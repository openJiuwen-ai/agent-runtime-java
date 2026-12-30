/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;

import java.nio.file.Path;
import java.util.Collection;

/**
 * Assembles the agent of one turn: connects its MCP servers, borrows its command runtime, then builds it.
 *
 * <p>The MCP servers come first because they are the step most likely to fail, and a turn that cannot have them must
 * not start. When a step fails, everything the earlier steps acquired is released before the failure is reported.
 *
 * @since 2026-12-23
 */
public final class EquippedAgentFactory implements RoutingAgentHandler.EquippedFactory {

    /** Obtains the MCP servers of one turn. */
    @FunctionalInterface
    public interface LeaseSource {
        /**
         * Connects the servers and marks them as used.
         *
         * @param scope owner of the servers
         * @param servers the servers, at least one
         * @return the lease
         */
        McpLease acquire(String scope, Collection<McpServerSpec> servers);
    }

    /** Builds the agent once everything it needs is available. */
    @FunctionalInterface
    public interface AgentBuilder {
        /**
         * Builds an agent.
         *
         * @param profile the model
         * @param workspace the directory the agent works in
         * @param options what the agent uses
         * @return a handler that has not been started
         */
        AgentHandler build(ModelProfile profile, Path workspace, HarnessOptions options);
    }

    /** Adds what the configuration of an instance prescribes for the agents of its requests. */
    @FunctionalInterface
    public interface InstanceOptions {
        /**
         * Adds the options of one agent. Runs after the options of the turn are set.
         *
         * @param options the options of the agent about to be built
         * @param request the request of the turn
         * @param workspace the directory the agent works in
         */
        void apply(HarnessOptions.Builder options, ServeRequest request, Path workspace);
    }

    private final LeaseSource leases;
    private final CommandRuntimeRegistry runtimes;
    private final Path fallbackWorkspace;
    private final boolean externalSandboxEnabled;
    private final InstanceOptions instanceOptions;
    private final AgentBuilder builder;

    /**
     * Creates the factory.
     *
     * @param leases source of the MCP servers; not asked for a turn without servers
     * @param runtimes owner of the command runtimes
     * @param fallbackWorkspace the directory an agent works in when its request names none
     * @param externalSandboxEnabled whether an external sandbox service is connected to this deployment; while
     *                              one is, no command runtime is borrowed and the command tools of the adapter
     *                              stay out of the agent, so that its {@code bash} tool is the one the model
     *                              reaches
     * @param instanceOptions adds the options of the instance a request names
     * @param builder builds the agent
     */
    public EquippedAgentFactory(LeaseSource leases, CommandRuntimeRegistry runtimes, Path fallbackWorkspace,
            boolean externalSandboxEnabled, InstanceOptions instanceOptions, AgentBuilder builder) {
        this.leases = leases;
        this.runtimes = runtimes;
        this.fallbackWorkspace = fallbackWorkspace;
        this.externalSandboxEnabled = externalSandboxEnabled;
        this.instanceOptions = instanceOptions;
        this.builder = builder;
    }

    @Override
    public AgentHandler build(ModelProfile profile, TurnEquipment equipment, ServeRequest request) {
        Path workspace = workspaceOf(request);
        McpLease lease = equipment.mcpServers().isEmpty() ? McpLease.none()
                : leases.acquire(equipment.mcpScope(), equipment.mcpServers());
        AgentHandler agent = null;
        try {
            agent = buildWithRuntime(profile, equipment, request, workspace, lease);
        } finally {
            if (agent == null) {
                lease.close();
            }
        }
        return agent;
    }

    private AgentHandler buildWithRuntime(ModelProfile profile, TurnEquipment equipment, ServeRequest request,
            Path workspace, McpLease lease) {
        // While an external sandbox service is connected, no command runtime is borrowed: the adapter leaves
        // its command tools out, so nothing would use the runtime, and a runtime that is borrowed must be
        // released by the handler. The handler still releases the workspace, which finds no runtime.
        ManagedCommandRuntime runtime = externalSandboxEnabled ? null : runtimes.acquire(workspace);
        AgentHandler agent = null;
        try {
            HarnessOptions.Builder options = HarnessOptions.builder()
                    .externalSandboxEnabled(externalSandboxEnabled)
                    .disableSkills(equipment.disabledSkills())
                    .mcpLease(lease)
                    // The permission engine asks before a restricted tool runs unless the session chose
                    // full access; the E2A handler writes the choice of the session into the request.
                    .permissionPolicy(!SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS
                            .equals(permissionProfileOf(request)));
            if (runtime != null) {
                options.commandRuntime(runtime);
            }
            equipment.skillDirectories().forEach(directory -> options.addSkillDirectory(directory.toString()));
            instanceOptions.apply(options, request, workspace);
            agent = builder.build(profile, workspace, options.build());
        } finally {
            if (agent == null) {
                runtimes.release(workspace);
            }
        }
        return new CommandScopedAgentHandler(agent, runtimes, workspace, lease);
    }

    /**
     * Returns the workspace the E2A handler attached to the request, or the process workspace when the request
     * carries none.
     */
    private Path workspaceOf(ServeRequest request) {
        Object directory = request.getMetadata() == null ? null : request.getMetadata().get("workspace_dir");
        return directory instanceof String text && !text.isBlank() ? Path.of(text) : fallbackWorkspace;
    }

    /**
     * Reads the permission profile the E2A handler attached to the request, defaulting to the profile that
     * applies the built-in policy.
     */
    private static String permissionProfileOf(ServeRequest request) {
        Object value = request.getMetadata() == null ? null
                : request.getMetadata().get(SessionMetadata.PermissionSelection.KEY);
        return value instanceof String text && !text.isBlank() ? text
                : SessionMetadata.PermissionSelection.PROFILE_DEFAULT;
    }
}
