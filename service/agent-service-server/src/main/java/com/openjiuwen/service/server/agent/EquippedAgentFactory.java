/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseIdentityStore;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryLifecyclePort;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext;
import com.openjiuwen.service.adapters.agentcore.harness.memory.ScopedMemoryLifecyclePort;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TaskMemoryRailFactory;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Assembles the agent of one turn: connects its MCP servers, then builds it.
 *
 * <p>The MCP servers come first because they are the step most likely to fail, and a turn that cannot have them must
 * not start. When a step fails, everything the earlier steps acquired is released before the failure is reported.
 *
 * @since 2026-12-23
 */
public final class EquippedAgentFactory implements RoutingAgentHandler.EquippedFactory {
    private final LeaseSource leases;
    private final InstanceServers instanceServers;
    private final Path fallbackWorkspace;
    private final InstanceOptions instanceOptions;
    private final AgentBuilder builder;
    private final MemoryLifecyclePort memoryLifecyclePort;
    private final EnterpriseAgentOptions enterpriseOptions;

    /**
     * Creates the factory.
     *
     * @param leases source of the MCP servers; not asked for a turn without servers
     * @param fallbackWorkspace the directory an agent works in when its request names none
     * @param instanceOptions adds the options of the instance a request names
     * @param builder builds the agent
     */
    public EquippedAgentFactory(LeaseSource leases, Path fallbackWorkspace,
            InstanceOptions instanceOptions, AgentBuilder builder) {
        this(leases, request -> McpLease.none(), fallbackWorkspace, instanceOptions, builder, null, null);
    }

    /**
     * Creates the factory for instances that prescribe MCP servers.
     *
     * @param leases source of the MCP servers; not asked for a turn without servers
     * @param instanceServers source of the MCP servers of the instance a request names
     * @param fallbackWorkspace the directory an agent works in when its request names none
     * @param instanceOptions adds the options of the instance a request names
     * @param builder builds the agent
     */
    public EquippedAgentFactory(LeaseSource leases, InstanceServers instanceServers,
            Path fallbackWorkspace, InstanceOptions instanceOptions, AgentBuilder builder) {
        this(leases, instanceServers, fallbackWorkspace, instanceOptions, builder, null, null);
    }

    public EquippedAgentFactory(LeaseSource leases, InstanceServers instanceServers,
            Path fallbackWorkspace, InstanceOptions instanceOptions, AgentBuilder builder,
            MemoryLifecyclePort memoryLifecyclePort, EnterpriseAgentOptions enterpriseOptions) {
        this.leases = leases;
        this.instanceServers = instanceServers;
        this.fallbackWorkspace = fallbackWorkspace;
        this.instanceOptions = instanceOptions;
        this.builder = builder;
        this.memoryLifecyclePort = memoryLifecyclePort;
        this.enterpriseOptions = enterpriseOptions;
    }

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

    /** Obtains the MCP servers the configuration of an instance prescribes. */
    @FunctionalInterface
    public interface InstanceServers {
        /**
         * Connects the servers and marks them as used. One that is not available is left out.
         *
         * @param request the request of the turn
         * @return the lease, {@link McpLease#none()} when the instance prescribes no servers
         */
        McpLease acquire(ServeRequest request);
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

    @Override
    public AgentHandler build(ModelProfile profile, TurnEquipment equipment, ServeRequest request) {
        Path workspace = workspaceOf(request);
        McpLease lease = equipment.mcpServers().isEmpty() ? McpLease.none()
                : leases.acquire(equipment.mcpScope(), equipment.mcpServers());
        AgentHandler agent = null;
        try {
            McpLease prescribed = instanceServers.acquire(request);
            // Both are released together from here on. A server of the user hides a prescribed one of the same name.
            lease = McpLease.of(lease, prescribed);
            List<String> refused = prescribed.missing().stream().filter(equipment.mcpNames()::contains)
                    .filter(name -> equipment.mcpServers().stream().noneMatch(own -> own.name().equals(name))).toList();
            if (!refused.isEmpty()) {
                throw new McpUnavailableException(refused, true);
            }
            agent = buildWithLease(profile, equipment, request, workspace, lease);
        } finally {
            if (agent == null) {
                lease.close();
            }
        }
        return agent;
    }

    private AgentHandler buildWithLease(ModelProfile profile, TurnEquipment equipment, ServeRequest request,
            Path workspace, McpLease lease) {
        HarnessOptions.Builder options = HarnessOptions.builder()
                .disableSkills(equipment.disabledSkills())
                .mcpLease(lease)
                // The permission engine asks before a restricted tool runs unless the session chose
                // full access; the E2A handler writes the choice of the session into the request.
                .permissionPolicy(!SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS
                        .equals(permissionProfileOf(request)));
        if (memoryLifecyclePort != null) {
            Optional<TenantMemoryOptions> tenant = MemoryRequestContext.resolve(request.getMetadata());
            options.memoryLifecyclePort(tenant.isEmpty()
                    ? new ScopedMemoryLifecyclePort(memoryLifecyclePort, Map.of())
                    : MemoryRequestContext.isPersonal(request.getMetadata())
                    ? ScopedMemoryLifecyclePort.forPersonal(memoryLifecyclePort, tenant.get())
                    : ScopedMemoryLifecyclePort.forTenant(memoryLifecyclePort, tenant.get()));
        }
        if (enterpriseOptions != null) {
            EnterpriseAgentOptions source = EnterpriseIdentityStore.namesAnAgent(request.getMetadata())
                    ? enterpriseOptions.forAgentIdentity() : enterpriseOptions;
            Optional<TaskMemoryRailFactory.TaskMemoryBundle> taskMemory = source.taskMemoryConfig()
                    .flatMap(config -> TaskMemoryRailFactory.bundle(config, userIdOf(request), workspace));
            if (taskMemory.isPresent()) {
                options.taskMemoryRail(taskMemory.get().rail());
                options.taskMemoryTools(taskMemory.get().tools());
            }
        }
        equipment.skillDirectories().forEach(directory -> options.addSkillDirectory(directory.toString()));
        instanceOptions.apply(options, request, workspace);
        AgentHandler agent = builder.build(profile, workspace, options.build());
        return new LeaseScopedAgentHandler(agent, lease);
    }

    /**
     * Returns the workspace the E2A handler attached to the request, or the process workspace when the request
     * carries none.
     *
     * @param request the request whose workspace is read
     * @return the workspace the E2A handler attached to the request, or the process workspace when the request carries
     *         none
     */
    private Path workspaceOf(ServeRequest request) {
        Object directory = request.getMetadata() == null ? null : request.getMetadata().get("workspace_dir");
        return directory instanceof String text && !text.isBlank() ? Path.of(text) : fallbackWorkspace;
    }

    /**
     * Reads the permission profile the E2A handler attached to the request, defaulting to the profile that
     * applies the built-in policy.
     *
     * @param request the request whose permission profile is read
     * @return the permission profile the E2A handler attached to the request, or the profile that applies the built-in
     *         policy
     */
    private static String permissionProfileOf(ServeRequest request) {
        Object value = request.getMetadata() == null ? null
                : request.getMetadata().get(SessionMetadata.PermissionSelection.KEY);
        return value instanceof String text && !text.isBlank() ? text
                : SessionMetadata.PermissionSelection.PROFILE_DEFAULT;
    }

    private static String userIdOf(ServeRequest request) {
        String userId = request == null ? null : request.getUserId();
        return userId == null || userId.isBlank() ? "main" : userId;
    }
}
