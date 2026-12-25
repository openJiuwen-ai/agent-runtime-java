/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;
import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Options applied on top of the built-in defaults when {@link HarnessAgentFactory} builds an agent.
 *
 * <p>Every list is copied on construction, so an options instance stays immutable after it is
 * handed to the factory.
 *
 * @since 0.1.0
 */
public final class HarnessOptions {

    private static final int DEFAULT_MAX_ITERATIONS = 25;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(600);

    private final List<Object> additionalRails;
    private final List<McpServerConfig> mcps;
    private final List<String> skillDirectories;
    private final boolean isTaskLoopEnabled;
    private final int maxIterations;
    private final Duration timeout;
    private final ManagedCommandRuntime commandRuntime;
    private final Function<Path, ManagedCommandRuntime> commandRuntimeFactory;
    private final boolean permissionPolicyEnabled;
    private final List<String> disabledSkills;
    private final McpLease mcpLease;
    private final Map<String, Object> permissionPolicyBody;
    private final HarnessCronBackend cronBackend;
    private final HarnessCronContext cronContext;

    private HarnessOptions(Builder builder) {
        this.additionalRails = List.copyOf(builder.additionalRails);
        this.mcps = List.copyOf(builder.mcps);
        this.skillDirectories = List.copyOf(builder.skillDirectories);
        this.isTaskLoopEnabled = builder.isTaskLoopEnabled;
        this.maxIterations = builder.maxIterations;
        this.timeout = builder.timeout;
        this.commandRuntime = builder.commandRuntime;
        this.commandRuntimeFactory = builder.commandRuntimeFactory;
        this.permissionPolicyEnabled = builder.permissionPolicyEnabled;
        this.disabledSkills = List.copyOf(builder.disabledSkills);
        this.mcpLease = builder.mcpLease;
        this.permissionPolicyBody = builder.permissionPolicyBody;
        this.cronBackend = builder.cronBackend;
        this.cronContext = builder.cronContext;
    }

    /**
     * Returns the options the single-agent runtime starts from.
     *
     * @return options with the task loop enabled, no extra rails, no MCP servers and no skills
     */
    public static HarnessOptions defaults() {
        return builder().build();
    }

    /**
     * Creates a builder seeded with the defaults.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the rails to add after the built-in ones, keeping order and skipping types already present.
     *
     * @return the additional rails
     */
    public List<Object> additionalRails() {
        return additionalRails;
    }

    /**
     * Returns the MCP servers to register.
     *
     * @return the MCP server configurations
     */
    public List<McpServerConfig> mcps() {
        return mcps;
    }

    /**
     * Returns the directories searched for skills.
     *
     * @return the skill directories
     */
    public List<String> skillDirectories() {
        return skillDirectories;
    }

    /**
     * Returns the skills the agent must neither list nor read.
     *
     * @return the front matter names of the disabled skills
     */
    public List<String> disabledSkills() {
        return disabledSkills;
    }

    /**
     * Returns the MCP servers this agent may use through connections it does not own. The caller that acquired the
     * lease closes it when the agent stops.
     *
     * @return the lease, never {@code null}
     */
    public McpLease mcpLease() {
        return mcpLease;
    }

    /**
     * Reports whether invoke and stream use the task-loop orchestration.
     *
     * @return whether the task loop is enabled
     */
    public boolean isTaskLoopEnabled() {
        return isTaskLoopEnabled;
    }

    /**
     * Returns the maximum number of reasoning iterations.
     *
     * @return the iteration limit
     */
    public int maxIterations() {
        return maxIterations;
    }

    /**
     * Returns the model request timeout.
     *
     * @return the timeout
     */
    public Duration timeout() {
        return timeout;
    }

    /**
     * Returns the runtime that executes shell commands for the agent, or {@code null} when the agent must not
     * run commands. Without a runtime the command tools are not registered.
     *
     * @return the command runtime, or {@code null}
     */
    public ManagedCommandRuntime commandRuntime() {
        return commandRuntime;
    }

    /**
     * Returns the factory that creates the runtime executing shell commands for the agent, or {@code null} when
     * the runtime is fixed by {@link #commandRuntime()} or the agent must not run commands. The factory is
     * called once per built agent with the workspace the agent works in, so the runtime can be confined to
     * that workspace. Without a runtime the command tools are not registered.
     *
     * @return the command runtime factory, or {@code null}
     */
    public Function<Path, ManagedCommandRuntime> commandRuntimeFactory() {
        return commandRuntimeFactory;
    }

    /**
     * Reports whether the permission engine of the built agent is enabled. When it is disabled, the permission
     * rail lets every tool call through without asking the user. The default is {@code true}, which applies the
     * built-in permission policy.
     *
     * @return whether the permission engine is enabled
     * @since 2026-12-21
     */
    public boolean isPermissionPolicyEnabled() {
        return permissionPolicyEnabled;
    }

    /**
     * Returns the permission policy that replaces the built-in one.
     *
     * @return the policy body, or {@code null} when the built-in policy applies
     * @since 2026-12-23
     */
    public Map<String, Object> permissionPolicyBody() {
        return permissionPolicyBody;
    }

    /**
     * Returns the backend that manages scheduled tasks for this agent, or {@code null} when the agent has no
     * cron tools.
     *
     * @return the cron backend, or {@code null}
     * @since 2026-12-24
     */
    public HarnessCronBackend cronBackend() {
        return cronBackend;
    }

    /**
     * Returns the request context the cron tools run in.
     *
     * @return the cron context, or {@code null} when {@link #cronBackend()} is {@code null}
     * @since 2026-12-24
     */
    public HarnessCronContext cronContext() {
        return cronContext;
    }

    /**
     * Builder for {@link HarnessOptions}.
     *
     * @since 0.1.0
     */
    public static final class Builder {
        private final List<Object> additionalRails = new ArrayList<>();
        private final List<McpServerConfig> mcps = new ArrayList<>();
        private final List<String> skillDirectories = new ArrayList<>();
        private boolean isTaskLoopEnabled = true;
        private int maxIterations = DEFAULT_MAX_ITERATIONS;
        private Duration timeout = DEFAULT_TIMEOUT;
        private ManagedCommandRuntime commandRuntime;
        private Function<Path, ManagedCommandRuntime> commandRuntimeFactory;
        private boolean permissionPolicyEnabled = true;
        private final List<String> disabledSkills = new ArrayList<>();
        private McpLease mcpLease = McpLease.none();
        private Map<String, Object> permissionPolicyBody;
        private HarnessCronBackend cronBackend;
        private HarnessCronContext cronContext;

        private Builder() {
        }

        /**
         * Enables the cron tools backed by the given scheduled-task backend.
         *
         * @param backend the cron backend, or {@code null} to leave cron tools out
         * @param context request context of this agent's chat turn
         * @return this builder
         * @since 2026-12-24
         */
        public Builder cronTools(HarnessCronBackend backend, HarnessCronContext context) {
            this.cronBackend = backend;
            this.cronContext = context;
            return this;
        }

        /**
         * Adds a rail after the built-in ones.
         *
         * @param rail the rail to add
         * @return this builder
         */
        public Builder addRail(Object rail) {
            this.additionalRails.add(rail);
            return this;
        }

        /**
         * Adds an MCP server to register.
         *
         * @param mcp the server configuration
         * @return this builder
         */
        public Builder addMcp(McpServerConfig mcp) {
            this.mcps.add(mcp);
            return this;
        }

        /**
         * Adds a directory searched for skills.
         *
         * @param directory the directory to add
         * @return this builder
         */
        public Builder addSkillDirectory(String directory) {
            this.skillDirectories.add(directory);
            return this;
        }

        /**
         * Keeps skills away from the agent: they are neither listed to the model nor readable through the skill tool.
         *
         * @param names front matter names of the disabled skills
         * @return this builder
         */
        public Builder disableSkills(Collection<String> names) {
            this.disabledSkills.addAll(names);
            return this;
        }

        /**
         * Lets the agent use MCP servers through connections owned by the caller. Unlike {@link #addMcp}, a server
         * added this way is visible to this agent only and stays connected when the agent stops.
         *
         * @param lease the lease; the caller closes it when the agent stops
         * @return this builder
         */
        public Builder mcpLease(McpLease lease) {
            this.mcpLease = Objects.requireNonNull(lease, "lease");
            return this;
        }

        /**
         * Sets whether the task-loop orchestration is used.
         *
         * @param enabled whether the task loop is enabled
         * @return this builder
         */
        public Builder taskLoop(boolean enabled) {
            this.isTaskLoopEnabled = enabled;
            return this;
        }

        /**
         * Sets the maximum number of reasoning iterations.
         *
         * @param iterations the iteration limit, must be positive
         * @return this builder
         * @throws IllegalArgumentException when the limit is not positive
         */
        public Builder maxIterations(int iterations) {
            if (iterations <= 0) {
                throw new IllegalArgumentException("maxIterations must be positive");
            }
            this.maxIterations = iterations;
            return this;
        }

        /**
         * Sets the model request timeout.
         *
         * @param value the timeout, must be positive
         * @return this builder
         * @throws IllegalArgumentException when the timeout is missing or not positive
         */
        public Builder timeout(Duration value) {
            if (value == null || value.isZero() || value.isNegative()) {
                throw new IllegalArgumentException("timeout must be positive");
            }
            this.timeout = value;
            return this;
        }

        /**
         * Sets the runtime that executes shell commands for the agent. The runtime is owned by the caller: the
         * factory registers it with the tools but never closes it.
         *
         * @param runtime the command runtime, or {@code null} to leave command tools unregistered
         * @return this builder
         */
        public Builder commandRuntime(ManagedCommandRuntime runtime) {
            this.commandRuntime = runtime;
            return this;
        }

        /**
         * Sets the factory that creates, for every built agent, the runtime executing its shell commands. The
         * factory is called with the workspace the agent works in; it must return a runtime confined to that
         * workspace, or {@code null} to leave command tools unregistered for that agent. The runtime is owned by
         * the caller: the factory registers it with the tools but never closes it. Cannot be combined with
         * {@link #commandRuntime(ManagedCommandRuntime)}.
         *
         * @param factory the command runtime factory
         * @return this builder
         * @throws NullPointerException when the factory is missing
         */
        public Builder commandRuntimeFactory(Function<Path, ManagedCommandRuntime> factory) {
            this.commandRuntimeFactory = Objects.requireNonNull(factory, "commandRuntimeFactory");
            return this;
        }

    /**
     * Sets whether the permission engine of the built agent is enabled. When it is disabled, every tool call
     * runs without asking the user. The default is {@code true}.
     *
     * @param enabled whether the permission engine is enabled
     * @return this builder
     * @since 2026-12-21
     */
    public Builder permissionPolicy(boolean enabled) {
        this.permissionPolicyEnabled = enabled;
        return this;
    }

    /**
     * Sets the permission policy that replaces the built-in one, such as the policy template an enterprise
     * instance is bound to. The body has the shape of the built-in {@code harness-permissions.yaml}; an
     * {@code enabled} key that is not {@code true} switches the engine off. When
     * {@link #permissionPolicy(boolean)} is set to {@code false} as well, the body is applied with
     * {@code enabled} set to {@code false}, so a session that chose full access is not asked for an approval
     * under the external policy either.
     *
     * @param body the policy body, or {@code null} to apply the built-in policy
     * @return this builder
     * @since 2026-12-23
     */
    public Builder externalPermissionPolicy(Map<String, Object> body) {
        this.permissionPolicyBody = body == null ? null
                : HarnessJson.MAPPER.convertValue(body, new TypeReference<Map<String, Object>>() { });
        return this;
    }

    /**
     * Adds the MCP servers a configuration source provides as {@code mcp.servers[]} entries, for instance the
     * MCP templates an enterprise instance is bound to. An entry that cannot be used is skipped with a
     * warning; the others are registered.
     *
     * @param ownerScope what the entries belong to; it separates the server ids of two owners that name a
     *                   server alike
     * @param entries the {@code mcp.servers[]} entries
     * @return this builder
     * @since 2026-12-23
     */
    public Builder addMcpServers(String ownerScope, List<Map<String, Object>> entries) {
        this.mcps.addAll(new HarnessMcpServers().build(ownerScope, entries));
        return this;
    }

        /**
         * Builds the options.
         *
         * @return the immutable options
         * @throws IllegalArgumentException when both a fixed runtime and a runtime factory are set
         */
        public HarnessOptions build() {
            if (commandRuntime != null && commandRuntimeFactory != null) {
                throw new IllegalArgumentException("commandRuntime and commandRuntimeFactory are exclusive");
            }
            return new HarnessOptions(this);
        }
    }
}
