/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.fasterxml.jackson.core.type.TypeReference;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.harness.security.HostGuard;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryLifecyclePort;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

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
    private final boolean isPermissionPolicyOn;
    private final List<String> disabledSkills;
    private final McpLease mcpLease;
    private final Map<String, Object> permissionPolicyBody;
    private final Function<String, Map<String, Object>> permissionPolicyFactory;
    private final String agentGuardMode;
    private final Consumer<RememberedPermission> permissionDecisionSink;
    private final Supplier<HostGuard> hostGuardFactory;
    private final Supplier<List<Map<String, Object>>> extensionConfig;
    private final SkillGrantStore skillGrantStore;
    private final Integer skillStaleInvokeLimit;
    private final Boolean isProgressiveToolEnabled;
    private final Boolean isKvCacheAffinityEnabled;
    private final HarnessCronBackend cronBackend;
    private final HarnessCronContext cronContext;
    private final MemoryLifecyclePort memoryLifecyclePort;
    private final Object taskMemoryRail;
    private final List<Tool> taskMemoryTools;

    private HarnessOptions(Builder builder) {
        this.additionalRails = List.copyOf(builder.additionalRails);
        this.mcps = List.copyOf(builder.mcps);
        this.skillDirectories = List.copyOf(builder.skillDirectories);
        this.isTaskLoopEnabled = builder.isTaskLoopEnabled;
        this.maxIterations = builder.maxIterations;
        this.timeout = builder.timeout;
        this.isPermissionPolicyOn = builder.isPermissionPolicyOn;
        this.disabledSkills = List.copyOf(builder.disabledSkills);
        this.mcpLease = builder.mcpLease;
        this.permissionPolicyBody = builder.permissionPolicyBody;
        this.permissionPolicyFactory = builder.permissionPolicyFactory;
        this.agentGuardMode = builder.agentGuardMode;
        this.permissionDecisionSink = builder.permissionDecisionSink;
        this.hostGuardFactory = builder.hostGuardFactory;
        this.extensionConfig = builder.extensionConfig;
        this.skillGrantStore = builder.skillGrantStore;
        this.skillStaleInvokeLimit = builder.skillStaleInvokeLimit;
        this.isProgressiveToolEnabled = builder.isProgressiveToolEnabled;
        this.isKvCacheAffinityEnabled = builder.isKvCacheAffinityEnabled;
        this.cronBackend = builder.cronBackend;
        this.cronContext = builder.cronContext;
        this.memoryLifecyclePort = builder.memoryLifecyclePort;
        this.taskMemoryRail = builder.taskMemoryRail;
        this.taskMemoryTools = List.copyOf(builder.taskMemoryTools);
    }

    /**
     * A permission decision the user asked to be remembered: {@code session_allow} for the rest of the
     * conversation, or {@code always_allow} for every conversation.
     *
     * @param sessionId the conversation the approval was given in; may be {@code null} or blank when the call
     *                  carries no conversation id
     * @param action {@code session_allow} or {@code always_allow}
     * @param toolName name of the tool the decision is about
     * @since 2026-12-24
     */
    public record RememberedPermission(String sessionId, String action, String toolName) {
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
     * Reports whether the permission engine of the built agent is enabled. When it is disabled, the permission
     * rail lets every tool call through without asking the user. The default is {@code true}, which applies the
     * built-in permission policy.
     *
     * @return whether the permission engine is enabled
     * @since 2026-12-21
     */
    public boolean isPermissionPolicyEnabled() {
        return isPermissionPolicyOn;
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
     * Returns the provider that gives the effective permission policy of a conversation, or {@code null} when
     * the built-in policy or {@link #permissionPolicyBody()} applies unchanged. The permission rail calls the
     * provider on every tool call with the conversation id it takes from the callback context, so a policy
     * that depends on the conversation, for instance one composed of a global, a user and a session layer,
     * is read at the moment of the decision and not fixed when the agent is built. That matters for pooled
     * agents, which serve one conversation after another.
     *
     * @return the policy provider, or {@code null}
     * @since 2026-12-24
     */
    public Function<String, Map<String, Object>> permissionPolicyFactory() {
        return permissionPolicyFactory;
    }

    /**
     * Returns the run mode of the AgentGuard rail of the built agent: {@code off}, {@code observe} or
     * {@code enforce}. The default is read from the {@code AGENT_GUARD_MODE} environment variable and is
     * {@code enforce} when the variable is not set or does not name a mode.
     *
     * @return the run mode, never {@code null}
     * @since 2026-12-24
     */
    public String agentGuardMode() {
        return agentGuardMode;
    }

    /**
     * Returns the sink that receives the permission decisions the user asked to be remembered. The permission
     * rail reports each one to it at the moment of the decision, in addition to writing it to the callback
     * context; the instance that owns the permission files implements it to persist the decision. The sink
     * never influences the decision itself, and an exception it throws is logged and swallowed.
     *
     * @return the sink, or {@code null} when none was set
     * @since 2026-12-24
     */
    public Consumer<RememberedPermission> permissionDecisionSink() {
        return permissionDecisionSink;
    }

    /**
     * Gives the factory of the host process guard, or {@code null} when the agent uses the guard of the process
     * it runs in. The guard refuses a command that would terminate the process the agent runs in or one it
     * started; see {@link HostGuard}. A deployment that runs the agent inside another process, or that starts
     * processes outside the tree of the agent, hands a factory that gives a guard built around its own process
     * set.
     *
     * @return the factory of the host process guard, {@code null} for the guard of the current process
     * @since 2026-12-29
     */
    public Supplier<HostGuard> hostGuardFactory() {
        return hostGuardFactory;
    }

    /**
     * Returns the source of the extension templates the rails of the agent may read. An agent serves several turns, so
     * the source is asked again for every turn.
     *
     * @return the source of the template rows, never {@code null}
     * @since 2026-12-29
     */
    public Supplier<List<Map<String, Object>>> extensionConfig() {
        return extensionConfig;
    }

    /**
     * Returns the store the skill grants of the agent live in, or {@code null} when the agent has no skill
     * authorization: an agent without a store keeps the personal-edition behavior and never asks for a skill.
     *
     * @return the store, or {@code null}
     * @since 2026-12-25
     */
    public SkillGrantStore skillGrantStore() {
        return skillGrantStore;
    }

    /**
     * Returns the number of turns without a skill tool call after which the skill active in a session
     * expires, or {@code null} when the default of {@code 5} applies. {@code 0} or less turns the expiry off.
     *
     * @return the limit, or {@code null}
     * @since 2026-12-26
     */
    public Integer skillStaleInvokeLimit() {
        return skillStaleInvokeLimit;
    }

    /**
     * Returns whether the enterprise advanced config turns progressive tools on, or {@code null} when it says nothing.
     *
     * <p>The switch is kept but not applied: agent-core-java has the rail that hides tools until they are searched
     * for, but not the search tool that finds them again, so mounting the rail leaves the model without any tool.
     *
     * @return whether the enterprise advanced config turns progressive tools on, or {@code null} when it says nothing
     */
    public Boolean progressiveToolEnabled() {
        return isProgressiveToolEnabled;
    }

    /**
     * Returns whether the enterprise advanced config turns KV cache affinity on, or {@code null} when
     * no enterprise switch applies and the harness keeps its model-based default.
     *
     * @return the switch, or {@code null}
     */
    public Boolean kvCacheAffinityEnabled() {
        return isKvCacheAffinityEnabled;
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
     * Returns the optional provider-independent memory lifecycle and tool port.
     *
     * @return the memory port, or {@code null} when none is configured
     */
    public MemoryLifecyclePort memoryLifecyclePort() {
        return memoryLifecyclePort;
    }

    /**
     * Returns the optional task/experience-memory rail.
     *
     * @return the task-memory rail, or {@code null} when none is configured
     */
    public Object taskMemoryRail() {
        return taskMemoryRail;
    }

    /**
     * Returns the optional task/experience-memory tools.
     *
     * @return the task-memory tools, never {@code null}
     */
    public List<Tool> taskMemoryTools() {
        return taskMemoryTools;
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
        private boolean isPermissionPolicyOn = true;
        private final List<String> disabledSkills = new ArrayList<>();
        private McpLease mcpLease = McpLease.none();
        private Map<String, Object> permissionPolicyBody;
        private Function<String, Map<String, Object>> permissionPolicyFactory;
        private String agentGuardMode = HarnessAgentGuardMode.fromEnvironment();
        private Consumer<RememberedPermission> permissionDecisionSink;
        private Supplier<HostGuard> hostGuardFactory;
        private Supplier<List<Map<String, Object>>> extensionConfig = List::of;
        private SkillGrantStore skillGrantStore;
        private Integer skillStaleInvokeLimit;
        private Boolean isProgressiveToolEnabled;
        private Boolean isKvCacheAffinityEnabled;
        private HarnessCronBackend cronBackend;
        private HarnessCronContext cronContext;
        private MemoryLifecyclePort memoryLifecyclePort;
        private Object taskMemoryRail;
        private final List<Tool> taskMemoryTools = new ArrayList<>();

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
         * @param isEnabled whether the task loop is enabled
         * @return this builder
         */
        public Builder taskLoop(boolean isEnabled) {
            this.isTaskLoopEnabled = isEnabled;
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
         * Sets whether the enterprise advanced config turns the progressive tool rail on.
         *
         * @param isEnabled the switch, {@code null} keeps the harness default
         * @return this builder
         */
        public Builder progressiveToolEnabled(Boolean isEnabled) {
            this.isProgressiveToolEnabled = isEnabled;
            return this;
        }

        /**
         * Sets whether the enterprise advanced config turns KV cache affinity on.
         *
         * @param isEnabled the switch, {@code null} keeps the model-based default
         * @return this builder
         */
        public Builder kvCacheAffinityEnabled(Boolean isEnabled) {
            this.isKvCacheAffinityEnabled = isEnabled;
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
     * Sets whether the permission engine of the built agent is enabled. When it is disabled, every tool call
     * runs without asking the user. The default is {@code true}.
     *
     * @param isEnabled whether the permission engine is enabled
     * @return this builder
     * @since 2026-12-21
     */
    public Builder permissionPolicy(boolean isEnabled) {
        this.isPermissionPolicyOn = isEnabled;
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
     * Sets the provider that gives the effective permission policy of a conversation. It replaces the
     * built-in policy and {@link #externalPermissionPolicy(Map)}: the permission rail asks the provider for
     * the policy on every tool call, with the conversation id of the call. The provider may return a policy
     * whose {@code enabled} key is not {@code true}; the rail then lets the call through without an approval,
     * the way it does for a disabled policy. When the provider is {@code null} the rail behaves as before.
     *
     * @param factory the policy provider, or {@code null}
     * @return this builder
     * @since 2026-12-24
     */
    public Builder permissionPolicyFactory(Function<String, Map<String, Object>> factory) {
        this.permissionPolicyFactory = factory;
        return this;
    }

    /**
     * Sets the store the skill grants of the agent live in. The skill authorization feature is mounted when
     * a store is set and the permission policy switches the feature on through
     * {@code skill_authorization.enabled}; the agent then asks before it loads the body of a skill that
     * asks for more than the policy allows.
     *
     * @param store the store, or {@code null} for no skill authorization
     * @return this builder
     * @since 2026-12-25
     */
    public Builder skillGrantStore(SkillGrantStore store) {
        this.skillGrantStore = store;
        return this;
    }

    /**
     * Sets the run mode of the AgentGuard rail of the built agent. An unknown value is rejected when the
     * options are built, instead of being read as {@code enforce} by the rail.
     *
     * @param mode {@code off}, {@code observe} or {@code enforce}
     * @return this builder
     * @throws IllegalArgumentException when the mode is missing or unknown
     * @since 2026-12-24
     */
    public Builder agentGuardMode(String mode) {
        this.agentGuardMode = HarnessAgentGuardMode.require(mode);
        return this;
    }

    /**
     * Sets the sink the permission rail reports remembered decisions to.
     *
     * @param sink receives every {@code session_allow} and {@code always_allow} the user gives, with the
     *             conversation id and the tool name
     * @return this builder
     * @since 2026-12-24
     */
    public Builder permissionDecisionSink(Consumer<RememberedPermission> sink) {
        this.permissionDecisionSink = sink;
        return this;
    }

    /**
     * Sets the memory lifecycle port of this agent.
     *
     * @param port memory lifecycle port
     * @return this builder
     */
    public Builder memoryLifecyclePort(MemoryLifecyclePort port) {
        this.memoryLifecyclePort = port;
        return this;
    }

    /**
     * Sets the task-memory rail of this agent.
     *
     * @param rail task-memory rail
     * @return this builder
     */
    public Builder taskMemoryRail(Object rail) {
        this.taskMemoryRail = rail;
        return this;
    }

    /**
     * Adds task-memory tools to this agent.
     *
     * @param tools task-memory tools
     * @return this builder
     */
    public Builder taskMemoryTools(Collection<Tool> tools) {
        if (tools != null) {
            this.taskMemoryTools.addAll(tools);
        }
        return this;
    }

    /**
     * Sets the factory of the host process guard; see {@link HarnessOptions#hostGuardFactory()}. The factory is
     * asked once, when the permission engine of an agent is rebuilt, so it should give a guard around a process
     * set the deployment keeps current.
     *
     * @param factory gives the host process guard; {@code null} for the guard of the current process
     * @return this builder
     * @since 2026-12-29
     */
    public Builder hostGuardFactory(Supplier<HostGuard> factory) {
        this.hostGuardFactory = factory;
        return this;
    }

    /**
     * Sets the number of turns without a skill tool call after which the skill active in a session expires.
     *
     * @param limit the limit, {@code null} for the default of {@code 5}, {@code 0} or less to turn it off
     * @return this builder
     * @since 2026-12-26
     */
    public Builder skillStaleInvokeLimit(Integer limit) {
        this.skillStaleInvokeLimit = limit;
        return this;
    }

    /**
     * Adds the MCP servers a configuration source provides as {@code mcp.servers[]} entries, for instance the
     * MCP templates an enterprise instance is bound to. An entry that cannot be used is skipped with a
     * warning; the others are registered.
     *
     * <p>Agent-core shows these servers to every agent with the same card id, which all agents of this runtime have.
     * Where agents of several owners run in one process, use {@code HarnessMcpServers#specs} with a lease of
     * {@code McpConnections#acquireAvailable} instead.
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
         * Sets the source of the extension templates, asked before every turn.
         *
         * @param source the source of the template rows
         * @return this builder
         * @since 2026-12-29
         */
        public Builder extensionConfig(Supplier<List<Map<String, Object>>> source) {
            this.extensionConfig = Objects.requireNonNull(source, "source");
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the immutable options
         */
        public HarnessOptions build() {
            return new HarnessOptions(this);
        }
    }
}
