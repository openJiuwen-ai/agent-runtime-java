/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.security.AgentGuardConfig;
import com.openjiuwen.harness.rails.security.AgentGuardRail;
import com.openjiuwen.harness.rails.security.SecurityRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.security.HostGuard;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPermissionGate;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPolicyPreflight;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PTools;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.A4PPromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.HarnessPromptTemplates;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.ResponsePromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptRail;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.SystemPromptRefreshRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.SkillAuthorizationMount;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessStreamEventRail;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronTools;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessToolContext;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessToolRegistry;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;
import com.openjiuwen.service.spec.spi.AgentHandler;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Builds the {@link DeepAgent} the AgentServer runs.
 *
 * <p>The product runtime uses DeepAgent as its base agent type. This factory wires the harness
 * prompt rails, the permission rail, the first-party tools and optional MCP servers into a
 * {@link DeepAgentConfig} before {@link HarnessFactory#createDeepAgent} is called. Every agent
 * instance receives a private Core resource scope so separately built agents never share
 * tool identities inside the process-wide resource manager.
 *
 * @since 0.1.0
 */
public final class HarnessAgentFactory {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(HarnessAgentFactory.class);
    private static final String HARNESS_AGENT_ID = "harness-deep-agent";
    private static final String DEFAULT_NAME = "Harness Deep agent";
    private static final String LANGUAGE = "zh-CN";
    private static final String TOOL_SCOPE_PREFIX = "harness.instance.";

    private HarnessAgentFactory() {
    }

    /**
     * Builds the default agent for a resolved model.
     *
     * @param model the resolved model connection
     * @param workspaceRoot the directory the agent works in
     * @return the configured DeepAgent
     */
    public static DeepAgent build(ModelDefinition model, Path workspaceRoot) {
        return build(model, workspaceRoot, HarnessOptions.defaults());
    }

    /**
     * Builds an agent with explicit options.
     *
     * @param model the resolved model connection
     * @param workspaceRoot the directory the agent works in
     * @param options rails, MCP servers, skills and loop settings to apply on top of the defaults
     * @return the configured DeepAgent
     */
    public static DeepAgent build(ModelDefinition model, Path workspaceRoot, HarnessOptions options) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(options, "options");
        Path resolvedWorkspace = workspace(workspaceRoot);
        HarnessToolContext toolContext = new HarnessToolContext(resolvedWorkspace);

        List<Object> tools = new ArrayList<>(HarnessToolRegistry.defaults().build(toolContext));
        if (options.cronBackend() != null) {
            tools.addAll(HarnessCronTools.create(options.cronBackend(), options.cronContext(), LANGUAGE,
                    HARNESS_AGENT_ID));
        }
        A4PPolicyPreflight.LateBinding a4pPreflight = null;
        if (options.a4pRuntime() != null) {
            a4pPreflight = new A4PPolicyPreflight.LateBinding();
            tools.addAll(A4PTools.create(options.a4pRuntime(), a4pPreflight, options.cronBackend(),
                    options.cronContext()));
        }
        return buildWithPrompt(model, resolvedWorkspace, options, tools, a4pPreflight);
    }

    /**
     * Builds an agent with an explicit tool list, for embedders and tests that need a scoped tool set.
     *
     * @param model the resolved model connection
     * @param workspaceRoot the directory the agent works in
     * @param options rails, MCP servers, skills and loop settings to apply on top of the defaults
     * @param tools the tools to register
     * @return the configured DeepAgent
     */
    public static DeepAgent build(ModelDefinition model, Path workspaceRoot, HarnessOptions options,
            List<Object> tools) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(tools, "tools");
        return buildWithPrompt(model, workspace(workspaceRoot), options, new ArrayList<>(tools), null);
    }

    /**
     * Builds the agent and wraps it as a pool-owned {@link AgentHandler} that restores persisted history.
     *
     * <p>This is the entry point for embedders that must not see agent-core types, such as the AgentServer
     * instance: it returns the protocol-neutral {@code AgentHandler} and hides the {@link DeepAgent} inside the
     * history-aware handler. The handler is owned by the lifecycle; calling {@code stop()} on it releases the
     * agent's tools without stopping the process-wide Runner.
     *
     * @param model the resolved model connection
     * @param workspaceRoot the directory the agent works in
     * @param options rails, MCP servers, skills and loop settings to apply on top of the defaults
     * @param lifecycle process owner shared by every agent built for this server
     * @return a handler ready to be invoked
     */
    public static AgentHandler buildHandler(ModelDefinition model, Path workspaceRoot, HarnessOptions options,
            PooledCoreRunnerLifecycle lifecycle) {
        DeepAgent agent = build(model, workspaceRoot, options);
        return new HistoryAwareCoreAgentHandler(agent, lifecycle, options.extensionConfig());
    }

    /**
     * Builds the agent from its tools, assembling its rails and binding the A4P intent tool to the permission rail.
     *
     * @param model the resolved model connection
     * @param workspaceRoot directory the agent works in
     * @param options rails, MCP servers, skills and loop settings to apply on top of the defaults
     * @param tools the tools to register
     * @param a4pPreflight binding of the A4P intent tool, {@code null} when the tool is not among the tools
     * @return the configured DeepAgent
     */
    private static DeepAgent buildWithPrompt(ModelDefinition model, Path workspaceRoot, HarnessOptions options,
            List<Object> tools, A4PPolicyPreflight.LateBinding a4pPreflight) {
        // Core's resource manager is process-global. Tool names stay public and stable,
        // but each built agent must own distinct resources and workspace closures.
        String toolScope = TOOL_SCOPE_PREFIX + UUID.randomUUID();
        List<Object> resolvedTools = scopeTools(tools, toolScope);
        List<String> skillDirectories = options.skillDirectories();
        // An empty enabled list means every skill of the directories except the disabled ones.
        SkillUseRail skillUseRail = new SkillUseRail(skillDirectories, "all", List.of(), options.disabledSkills());
        Map<String, Object> policy = permissionPolicy(options);
        List<String> toolNames = collectToolNames(resolvedTools);
        SkillAuthorizationMount.Mounted skillAuthorization = SkillAuthorizationMount.mounted(
                new SkillAuthorizationMount.MountRequest(options.skillGrantStore(), policy, workspaceRoot,
                        skillUseRail::getSkillsMeta, () -> skillDirectories, toolNames,
                        options.skillStaleInvokeLimit(), options.permissionPolicyFactory(),
                        options.permissionDecisionSink(), options.a4pRuntime()));
        if (skillAuthorization != null) {
            resolvedTools.add(new ScopedAgentTool(toolScope, skillAuthorization.completeTool()));
        }
        List<Object> rails = defaultRails(options, workspaceRoot, skillUseRail, skillAuthorization);
        if (a4pPreflight != null) {
            // The intent tool asks the permission rail of this agent what its policy says about an action.
            rails.stream().filter(A4PPolicyPreflight.class::isInstance).map(A4PPolicyPreflight.class::cast)
                    .forEach(a4pPreflight::bind);
        }
        DeepAgentConfig agentConfig = buildAgentConfig(workspaceRoot, model, options, resolvedTools, rails);
        AgentCard card = AgentCard.builder().id(HARNESS_AGENT_ID).name(DEFAULT_NAME)
                .description("Harness Deep agent").build();
        Workspace workspace = Workspace.builder().rootPath(workspaceRoot.toString()).language(LANGUAGE).build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, agentConfig, workspace);
        // HarnessFactory registers tool instances with ResourceMgr only. DeepAgent.registerHarnessTool
        // is the public forwarder that also adds the ToolCard to AbilityManager.tools; without it
        // the LLM emits a tool call whose name dispatch cannot resolve.
        registerToolsWithAbilityManager(agent, resolvedTools);
        attachMcpLease(agent, options);
        return agent;
    }

    /**
     * Wraps every tool in a scope private to one built agent.
     *
     * @param tools the tools to scope
     * @param toolScope the resource scope prefix of the agent
     * @return the scoped tools, keeping non-tool entries unchanged
     */
    private static List<Object> scopeTools(List<Object> tools, String toolScope) {
        List<Object> resolvedTools = new ArrayList<>();
        for (Object candidate : tools) {
            resolvedTools.add(candidate instanceof Tool tool ? new ScopedAgentTool(toolScope, tool) : candidate);
        }
        return resolvedTools;
    }

    /**
     * Collects the card names of the tools in a resolved tool list.
     *
     * @param resolvedTools the tools of the agent
     * @return the tool card names in list order
     */
    private static List<String> collectToolNames(List<Object> resolvedTools) {
        List<String> toolNames = new ArrayList<>();
        for (Object tool : resolvedTools) {
            if (tool instanceof Tool toolInstance) {
                toolNames.add(toolInstance.getCard().getName());
            }
        }
        return toolNames;
    }

    /**
     * Builds the DeepAgent configuration of one agent.
     *
     * @param workspaceRoot the directory the agent works in
     * @param model the resolved model connection
     * @param options rails, MCP servers, skills and loop settings of the agent
     * @param resolvedTools the tools of the agent
     * @param rails the rails of the agent
     * @return the configuration passed to the harness factory
     */
    private static DeepAgentConfig buildAgentConfig(Path workspaceRoot, ModelDefinition model,
            HarnessOptions options, List<Object> resolvedTools, List<Object> rails) {
        String workspacePath = workspaceRoot.toString();
        return DeepAgentConfig.builder()
            .systemPrompt(HarnessPromptTemplates.identityAndTaskExecution())
            .maxIterations(options.maxIterations())
            .language(LANGUAGE)
            .workspacePath(workspacePath)
            .tools(resolvedTools)
            .rails(rails)
            .mcps(options.mcps())
            .subagents(List.of())
            .skillDirectories(options.skillDirectories())
            .skillMode("all")
            .enableSkillDiscovery(true)
            .model(buildModel(model, options.timeout()))
            .restrictToWorkDir(true)
            .enableTaskLoop(options.isTaskLoopEnabled())
            .enableTaskPlanning(false)
            .addGeneralPurposeAgent(false)
            .isEnableKvCacheAffinity(options.kvCacheAffinityEnabled() != null
                    ? options.kvCacheAffinityEnabled() : isAscendAffinityModel(model))
            .build();
    }

    /**
     * Attaches the caller-owned MCP lease to the agent, closing the agent when attaching fails.
     *
     * @param agent the agent to attach the lease to
     * @param options the options carrying the lease
     */
    private static void attachMcpLease(DeepAgent agent, HarnessOptions options) {
        boolean isAttached = false;
        try {
            options.mcpLease().attachTo(agent);
            isAttached = true;
        } finally {
            if (!isAttached) {
                // The caller never receives this agent, so nobody else can release its registered tools.
                agent.close();
            }
        }
    }

    /**
     * Backfills {@code AbilityManager.tools} through DeepAgent's public {@code registerHarnessTool}.
     *
     * @param agent the agent to register the tools with
     * @param tools the tools to register
     */
    private static void registerToolsWithAbilityManager(DeepAgent agent, List<Object> tools) {
        for (Object tool : tools) {
            if (tool instanceof Tool toolInstance && toolInstance.getCard() != null) {
                agent.registerHarnessTool(toolInstance);
            }
        }
    }

    /**
     * Registers the harness model client provider with Agent Core.
     *
     * <p>Agent Core validates {@code clientProvider} against the client registry when a
     * {@link ModelClientConfig} is built, so the provider must be registered before any model
     * configuration is created.
     */
    public static void ensureModelProviderRegistered() {
        DefaultModelClientFactories.ensureRegistered();
        Model.registerFactory(new Model.ModelClientFactory() {
            @Override
            public String providerName() {
                return HarnessOpenAiCompatibleModelClient.PROVIDER_NAME;
            }

            @Override
            public HarnessOpenAiCompatibleModelClient create(ModelRequestConfig modelConfig,
                    ModelClientConfig clientConfig) {
                return new HarnessOpenAiCompatibleModelClient(modelConfig, clientConfig);
            }
        });
    }

    private static boolean isAscendAffinityModel(ModelDefinition model) {
        return "ascend_affinity".equalsIgnoreCase(model.provider().trim());
    }

    private static Model buildModel(ModelDefinition model, Duration timeout) {
        ensureModelProviderRegistered();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
            .clientProvider(HarnessOpenAiCompatibleModelClient.PROVIDER_NAME)
            .apiKey(model.apiKey())
            .apiBase(model.apiBase())
            .timeout(timeout.toMillis() / 1000.0D)
            .verifySsl(model.sslVerify())
            .build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
            .modelName(model.modelName())
            .build();
        return new Model(clientConfig, requestConfig);
    }

    /**
     * Builds the rails every agent has: the prompt rails, the stream rail, the skill rail, the security rail,
     * the AgentGuard rail and the permission rail, followed by the rails the options add. An agent with the
     * skill authorization feature gets the rails of that feature in place of the plain permission rail.
     *
     * @param options the options carrying the AgentGuard mode and the additional rails
     * @param workspaceRoot directory the agent works in
     * @param skillUseRail the skill rail of the agent, shared with the skill authorization feature
     * @param skillAuthorization the mounted skill authorization feature, or {@code null} when it is not mounted
     * @return the rails of the agent
     */
    private static List<Object> defaultRails(HarnessOptions options, Path workspaceRoot,
            SkillUseRail skillUseRail, SkillAuthorizationMount.Mounted skillAuthorization) {
        List<Object> result = new ArrayList<>();
        result.add(new RuntimePromptRail());
        if (options.a4pRuntime() != null) {
            result.add(new A4PPromptRail(options.a4pRuntime()));
        }
        result.add(new ResponsePromptRail());
        result.add(new HarnessStreamEventRail());
        result.add(new SysOperationRail());
        result.add(skillUseRail);
        result.add(new SecurityRail());
        AgentGuardRail agentGuard = agentGuardRail(options.agentGuardMode());
        if (agentGuard != null) {
            result.add(agentGuard);
        }
        if (skillAuthorization != null) {
            result.add(skillAuthorization.featureSync());
            result.add(skillAuthorization.gate());
            result.add(skillAuthorization.permission());
            if (skillAuthorization.activeState() != null) {
                result.add(skillAuthorization.activeState());
            }
        } else {
            result.add(permissionRail(workspaceRoot, options));
        }
        // Its priority, not this position, makes it run after every rail that contributes a prompt section.
        result.add(new SystemPromptRefreshRail());
        for (Object rail : options.additionalRails()) {
            if (rail != null
                    && result.stream().noneMatch(existing -> existing.getClass().equals(rail.getClass()))) {
                result.add(rail);
            }
        }
        return result;
    }

    /**
     * Builds the AgentGuard rail for one agent.
     *
     * <p>The rail keeps the scripts it has seen and the secrets it has observed per conversation, in the rail
     * instance, so every agent gets its own rail. The tool names of the harness tools match the rail's built-in
     * tables; the web search tool is not among the dedicated outbound tools of the rail and is added here, so
     * a search that carries a secret is inspected.
     *
     * @param mode {@code off}, {@code observe} or {@code enforce}
     * @return the rail, or {@code null} when the mode is {@code off}
     */
    private static AgentGuardRail agentGuardRail(String mode) {
        if (HarnessAgentGuardMode.OFF.equals(mode)) {
            return null;
        }
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.putAll(HarnessAgentGuardMode.configuration(mode));
        configuration.put("rules", Map.of("outbound_tools", List.of("web_free_search")));
        return new AgentGuardRail(AgentGuardConfig.fromMap(configuration));
    }

    /**
     * Builds the permission rail of an agent without the skill authorization feature.
     *
     * <p>A policy provider, set through {@link HarnessOptions.Builder#permissionPolicyFactory}, wins over the
     * other two sources: the rail asks it for the policy of the conversation on every tool call. Otherwise an
     * external policy body replaces the built-in policy. With the policy enabled the rail applies that policy
     * unchanged. With the policy disabled the rail is built from the same policy with {@code enabled} set to
     * {@code false}: the rail re-reads the policy on every tool call and lets a tool through without asking
     * when {@code enabled} is not {@code true}, so every tool of such an agent runs without approval.
     *
     * @param workspaceRoot directory the agent works in
     * @param options the options carrying the policy sources
     * @return the permission rail
     */
    private static HarnessPermissionRail permissionRail(Path workspaceRoot, HarnessOptions options) {
        Function<String, Map<String, Object>> policyFactory = options.permissionPolicyFactory();
        A4PPermissionGate a4pGate = options.a4pRuntime();
        if (policyFactory != null) {
            return new HarnessPermissionRail(policyFactory, workspaceRoot, options.permissionDecisionSink(),
                    guardOf(options), a4pGate);
        }
        boolean isEnabled = options.isPermissionPolicyEnabled();
        Map<String, Object> policyBody = options.permissionPolicyBody();
        if (isEnabled && policyBody == null) {
            return new HarnessPermissionRail(HarnessPermissionRail.builtInPermissions(), workspaceRoot,
                    guardOf(options), a4pGate);
        }
        return new HarnessPermissionRail(permissionPolicy(isEnabled, policyBody), workspaceRoot, guardOf(options),
                a4pGate);
    }

    /**
     * Resolves the permission policy the skill authorization feature of an agent is mounted for.
     *
     * <p>An agent whose policy comes from a provider is mounted for the policy the provider gives a
     * conversation without an id, which is also the policy the permission rail fixes its intercepted tools
     * from. Otherwise an external policy body replaces the built-in policy. With the policy enabled that body
     * applies unchanged. With the policy disabled the body is used with {@code enabled} set to {@code false}:
     * the permission rail re-reads the policy on every tool call and lets a tool through without asking when
     * {@code enabled} is not {@code true}, so every tool of such an agent runs without approval.
     *
     * @param options the options carrying the policy sources
     * @return the policy the rails of the agent decide against
     */
    private static Map<String, Object> permissionPolicy(HarnessOptions options) {
        Function<String, Map<String, Object>> policyFactory = options.permissionPolicyFactory();
        Map<String, Object> policyBody = options.permissionPolicyBody();
        if (policyFactory != null) {
            Map<String, Object> provided = policyFactory.apply(null);
            if (provided != null) {
                policyBody = provided;
            }
        }
        return permissionPolicy(options.isPermissionPolicyEnabled(), policyBody);
    }

    /**
     * Resolves the permission policy of one agent.
     *
     * <p>An external policy body replaces the built-in policy. With the policy enabled that body applies
     * unchanged. With the policy disabled the body is used with {@code enabled} set to {@code false}: the
     * permission rail re-reads the policy on every tool call and lets a tool through without asking when
     * {@code enabled} is not {@code true}, so every tool of such an agent runs without approval.
     *
     * @param isEnabled whether the permission engine asks the user before a restricted tool runs
     * @param policyBody the policy that replaces the built-in one, or {@code null} to apply the built-in policy
     * @return the policy the rails of the agent decide against
     */
    private static Map<String, Object> permissionPolicy(boolean isEnabled, Map<String, Object> policyBody) {
        if (isEnabled && policyBody == null) {
            return HarnessPermissionRail.builtInPermissions();
        }
        if (policyBody != null && !(policyBody.get("enabled") instanceof Boolean)) {
            // A body without a boolean enabled leaves the engine off, the way Python's
            // permission_config.get("enabled") is not True means off; say so, so a template that forgot
            // the key does not silently disable the approvals.
            LOG.warn("external permission policy has no boolean 'enabled'; the permission engine stays off "
                    + "for this agent");
        }
        Map<String, Object> policy = new LinkedHashMap<>(
                policyBody == null ? HarnessPermissionRail.builtInPermissions() : policyBody);
        if (!isEnabled) {
            policy.put("enabled", false);
        }
        return policy;
    }

    /**
     * Gives the host process guard the options name, or {@code null} when the agent uses the guard of the
     * process it runs in.
     *
     * @param options the options carrying the guard factory
     * @return the guard, {@code null} for the one of the current process
     */
    private static HostGuard guardOf(HarnessOptions options) {
        Supplier<HostGuard> factory = options.hostGuardFactory();
        return factory == null ? null : factory.get();
    }

    private static Path workspace(Path workspaceRoot) {
        return Objects.requireNonNull(workspaceRoot, "workspaceRoot").toAbsolutePath().normalize();
    }
}
