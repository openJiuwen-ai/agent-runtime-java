/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessLifecycleConfiguration;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessQuotaRail;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.LinkMtlsProfile;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseIdentityStore;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.CommandRuntimeRegistry;
import com.openjiuwen.service.server.agent.CommandScopedAgentHandler;
import com.openjiuwen.service.server.agent.ConfigRequestHandler;
import com.openjiuwen.service.server.agent.DotEnv;
import com.openjiuwen.service.server.agent.LifecycleInterruptHandler;
import com.openjiuwen.service.server.agent.ModelProfile;
import com.openjiuwen.service.server.agent.PooledAgentHandler;
import com.openjiuwen.service.server.agent.PermissionLayers;
import com.openjiuwen.service.server.agent.PermissionRequestHandler;
import com.openjiuwen.service.server.agent.ProjectRequestHandler;
import com.openjiuwen.service.server.agent.RoutingAgentHandler;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionPaths;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Assembles the AgentServer instance on top of the service SDK.
 *
 * <p>The SDK's own auto-configurations, reached through the {@code agent-service-app} dependency, provide the
 * orchestrator, the stream registry and the lifecycle management; this class only adds what is specific to the
 * instance: the session store, the model configuration, the registry of the agents' command runtimes, the
 * routing handler and the E2A request handler. The REST ingress of the SDK is switched off by this application's
 * {@code application.yml}, so the only ingress is the E2A protocol layer.
 *
 * <p>Nothing in this module names an agent-core type (design R7, invariant I7): the agent of each request is
 * built through the harness entry points of the adapter.
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
@Import(HarnessLifecycleConfiguration.class)
public class AgentServerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AgentServerConfiguration.class);

    /**
     * Creates the file based session store of the personal edition and clears the processing flag that a
     * previous process may have left behind.
     *
     * <p>The flag is written before a chat request runs and cleared when it ends; a process that dies in
     * between leaves it set, and such a session would stay {@code is_active} forever. The reset runs once,
     * before the store serves its first request (design R6, invariant I4). A session whose metadata cannot
     * be rewritten is reported and left as it is; it does not prevent the instance from starting.
     *
     * <p>The enterprise edition does not use this bean per request: its stores resolve per request to the
     * tenant's directories (design D11, section 5.15), where the processing flags reset when the tenant is
     * first visited.
     *
     * @param properties startup parameters
     * @return the session store
     */
    @Bean
    @ConditionalOnMissingBean(SessionStore.class)
    public SessionStore sessionStore(AgentServerProperties properties) {
        SessionStore store = new FileSessionStore(properties.resolveSessionsDirectory());
        List<String> stuck = store.resetProcessing();
        if (!stuck.isEmpty()) {
            log.warn("Could not clear the processing flag of {} session(s) at startup: {}", stuck.size(), stuck);
        }
        return store;
    }

    /**
     * Creates the project registry the project RPCs read and write, at the file the Python kernel uses
     * (design D9), so a personal-edition install shares its projects without configuration.
     *
     * @param properties startup parameters
     * @return the project store
     */
    @Bean
    @ConditionalOnMissingBean(ProjectStore.class)
    public ProjectStore projectStore(AgentServerProperties properties) {
        return new FileProjectStore(properties.resolveProjectsFile(),
                properties.resolveDataDirectory().resolve("workspace"));
    }

    /**
     * Creates the handler of the five configuration RPCs. It reads the model configuration through the
     * reader bean and serializes writes through the process-wide save lock.
     *
     * @param models model configuration reader
     * @return the configuration handler
     */
    @Bean
    @ConditionalOnMissingBean(ConfigRequestHandler.class)
    public ConfigRequestHandler configRequestHandler(YamlModelConfigReader models) {
        return new ConfigRequestHandler(models);
    }

    /**
     * Creates the handler of the nine project RPCs on top of the registry bean.
     *
     * @param projects project registry
     * @param sessions session storage, for the session counts and the session lists of a project
     * @param properties startup parameters, for the agent home the project answers reference
     * @return the project handler
     */
    @Bean
    @ConditionalOnMissingBean(ProjectRequestHandler.class)
    public ProjectRequestHandler projectRequestHandler(ProjectStore projects, SessionStore sessions,
            AgentServerProperties properties) {
        return new ProjectRequestHandler(projects, sessions, properties.resolveDataDirectory());
    }

    /**
     * Creates the three permission layers of the personal edition: the built-in policy with the
     * {@code permissions} section of the gateway's {@code config.yaml} over it, the user layer beside that file
     * and the session layer of each conversation. The layers are read again whenever a file changes, so an
     * edit takes effect on the next tool call without a restart.
     *
     * <p>The enterprise edition has no such layers: its policy comes from the gateway, see
     * {@link EnterpriseAgentOptions#permissionPolicy(String)}, and the Java side stores none of it.</p>
     *
     * @param properties startup parameters
     * @return the layers of the personal edition
     */
    @Bean
    @ConditionalOnMissingBean(PermissionLayers.class)
    public PermissionLayers permissionLayers(AgentServerProperties properties) {
        return new PermissionLayers(SessionPaths.personal(properties.resolveDataDirectory()),
                properties.resolveConfigFile());
    }

    /**
     * Creates the handler of the thirteen permission configuration RPCs. It reads and writes the
     * {@code permissions} section of the gateway's {@code config.yaml} and the user layer beside it. The
     * enterprise edition does not write permissions: its policy comes from the permissions template of the
     * gateway, so {@code permissions.policy.set} answers {@code FORBIDDEN} there.
     *
     * @param layers the three permission layers of the personal edition
     * @param properties startup parameters, for the {@code config.yaml} the RPCs read and write
     * @param edition the edition switch
     * @return the permission configuration handler
     */
    @Bean
    @ConditionalOnMissingBean(PermissionRequestHandler.class)
    public PermissionRequestHandler permissionRequestHandler(PermissionLayers layers, AgentServerProperties properties,
            EnterpriseEdition edition) {
        return new PermissionRequestHandler(layers, properties.resolveConfigFile(), edition.isEnterprise());
    }

    /**
     * Creates the model configuration reader for the gateway's {@code config.yaml}, with the gateway's
     * {@code .env} next to it as the second source of credentials.
     *
     * <p>The personal edition writes an API key to {@code <config directory>/.env}, never to {@code config.yaml},
     * so a reader over the YAML file alone would report every model as unconfigured. The file is looked up next
     * to {@code config.yaml} because that is where the gateway puts it.
     *
     * @param properties startup parameters
     * @return the reader
     */
    @Bean
    @ConditionalOnMissingBean(YamlModelConfigReader.class)
    public YamlModelConfigReader modelConfigReader(AgentServerProperties properties) {
        Path configFile = properties.resolveConfigFile();
        DotEnv dotenv = new DotEnv(configFile.getParent().resolve(".env"));
        return new YamlModelConfigReader(configFile, System::getenv, dotenv);
    }

    /**
     * Creates the hook that carries the SDK's lifecycle interrupts to the running agent.
     *
     * <p>Without it a shutdown drain or an A2A pause or terminate only cancels the stream, and the model loop
     * keeps running until it ends on its own. The SDK collects every {@code AgentInterruptHandler} bean and
     * isolates each one, so adding this hook changes nothing for the SDK's other callers.
     *
     * @param routing the process-wide handler whose conversations are interrupted
     * @return the hook
     */
    @Bean
    @ConditionalOnMissingBean(LifecycleInterruptHandler.class)
    public LifecycleInterruptHandler lifecycleInterruptHandler(RoutingAgentHandler routing) {
        return new LifecycleInterruptHandler(routing);
    }

    /**
     * Creates the owner of the command runtimes of every agent of this process.
     *
     * <p>A command runtime is confined to one directory, so each request agent gets a runtime for its own
     * workspace rather than sharing one. The registry creates them on demand, terminates the commands of a
     * session on interrupt and closes everything that is still open when the context shuts down.
     *
     * @return the registry
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(CommandRuntimeRegistry.class)
    public CommandRuntimeRegistry commandRuntimeRegistry() {
        return new CommandRuntimeRegistry();
    }

    /**
     * Creates the pool that lends agents to the requests of a tenant.
     *
     * <p>The personal edition keeps no agent: every request builds its own, as before. The enterprise edition
     * keeps one agent per slot for each tenant, within the limits the environment gives (design D5).
     *
     * @param edition the edition the process runs
     * @return the pool
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentPool.class)
    public AgentPool agentPool(EnterpriseEdition edition) {
        // The default tenant, which a request without an identity belongs to, is never evicted.
        return AgentPool.of(edition, Set.of(TenantKey.of(null, null, null)));
    }

    /**
     * Creates the process-wide handler the SDK orchestrator talks to.
     *
     * <p>Each request runs on an agent the {@link AgentPool} lends it, built from the model the request
     * resolved to in the workspace of its session. The personal edition gets a fresh agent for every request
     * and releases it when the request ends. The command runtime an agent borrows is released with the agent.
     *
     * <p>An enterprise request assembles its agent with the configuration the instance resolved to: the MCP
     * servers and the permission policy of its templates replace the local ones, and the timeout of its model
     * template replaces the default request time. A request without an enterprise configuration assembles the
     * agent as before.
     *
     * @param lifecycle process owner of the Runner, provided by {@link HarnessLifecycleConfiguration}
     * @param runtimes owner of the command runtimes
     * @param properties startup parameters, for the skills directory
     * @param enterpriseOptions the enterprise configuration source, absent for the personal edition
     * @param pool the pool that lends agents to requests
     * @return the routing handler
     */
    @Bean
    @ConditionalOnMissingBean(AgentHandler.class)
    public RoutingAgentHandler routingAgentHandler(PooledCoreRunnerLifecycle lifecycle, CommandRuntimeRegistry runtimes,
            AgentServerProperties properties, ObjectProvider<EnterpriseAgentOptions> enterpriseOptions,
            AgentPool pool, EnterpriseWorkspace workspace, PermissionLayers permissionLayers) {
        Path fallback = properties.resolveDataDirectory().resolve("workspace");
        String skillsDirectory = properties.resolveDataDirectory().resolve("skills").toString();
        EnterpriseAgentOptions enterprise = enterpriseOptions.getIfAvailable(() -> EnterpriseAgentOptions.EMPTY);
        AgentPool.Disposer<AgentHandler> disposer = AgentHandler::stop;
        return new RoutingAgentHandler((profile, request) -> {
            // One slot per session mode and project of the tenant; the agent of a slot is rebuilt when the
            // model or the permission profile the request is bound to changes.
            String slot = textOf(request, "mode") + "\n" + textOf(request, "work_mode") + "\n"
                    + textOf(request, "project_dir");
            AgentPool.Lease<AgentHandler> lease = pool.acquire(textOf(request, AgentServerHandler.TENANT_KEY_KEY),
                    slot, new AgentVariant(profile, permissionProfileOf(request)),
                    () -> assemble(profile, request, fallback, skillsDirectory, runtimes, lifecycle, enterprise,
                            workspace, permissionLayers),
                    disposer);
            return lease.pooled()
                    ? new PooledAgentHandler(lease.agent(), () -> pool.release(lease, disposer))
                    : lease.agent();
        });
    }

    /** What an agent was built for besides its slot; a request bound to something else gets a rebuilt agent. */
    private record AgentVariant(ModelProfile profile, String permissionProfile) {
    }

    /**
     * Builds the agent of a request from scratch.
     *
     * @param profile the model profile of the request
     * @param request the request the agent serves
     * @param fallback the workspace of the default project
     * @param skillsDirectory directory of the skills
     * @param runtimes owner of the command runtimes
     * @param lifecycle owner of the pooled runners
     * @param enterprise the enterprise configuration source, {@link EnterpriseAgentOptions#EMPTY} for the
     *        personal edition
     * @param workspace the enterprise workspace service
     * @param permissionLayers the permission layers of the personal edition
     * @return the agent handler
     */
    private static AgentHandler assemble(ModelProfile profile, ServeRequest request, Path fallback,
            String skillsDirectory, CommandRuntimeRegistry runtimes, PooledCoreRunnerLifecycle lifecycle,
            EnterpriseAgentOptions enterprise, EnterpriseWorkspace workspace, PermissionLayers permissionLayers) {
        Path agentWorkspace = workspaceOf(request, fallback);
        boolean fullAccess = SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS
                .equals(permissionProfileOf(request));
        HarnessOptions.Builder options = HarnessOptions.builder()
                .commandRuntimeFactory(runtimes::acquire)
                .addSkillDirectory(skillsDirectory);
        String botId = botIdOf(request);
        String tenantKey = textOf(request, AgentServerHandler.TENANT_KEY_KEY);
        if (botId == null) {
            // The personal edition composes the policy of every tool call from the three layers, so a change to
            // one of the files applies without a rebuild. A session that chose full access runs with the engine
            // off, whatever the layers say: the choice is the session's and nothing below it lifts it.
            options.permissionPolicyFactory(sessionId -> {
                Map<String, Object> effective = new LinkedHashMap<>(permissionLayers.effective(sessionId));
                if (!fullAccess) {
                    return effective;
                }
                effective.put("enabled", false);
                return effective;
            });
            // A decision the user asked to be remembered is written to the layer it belongs to at the moment
            // the allowed call resumes, so the next call of the same tool is not asked about again.
            options.permissionDecisionSink(remembered -> remember(remembered, permissionLayers));
        } else {
            // The permission engine asks before a restricted tool runs unless the session chose full access;
            // the E2A handler writes the choice of the session into the request.
            options.permissionPolicy(!fullAccess);
            // The scope keeps the server ids of two instances apart that name a server alike.
            EnterpriseAgentOptions source = EnterpriseIdentityStore.namesAnAgent(request.getMetadata())
                    ? enterprise.forAgentIdentity() : enterprise;
            options.addMcpServers("enterprise-" + botId, source.mcpServers(botId));
            source.permissionPolicy(botId).ifPresent(options::externalPermissionPolicy);
            // The react template's data carries the harness settings the Java side has: the iteration cap
            // and the task loop switch. The remaining react keys, the advanced switches and the execution
            // guard have no Java harness config item yet and stay loaded but unapplied.
            source.react(botId).ifPresent(react -> applyReact(options, react));
            if (tenantKey != null && !tenantKey.isBlank()) {
                workspace.syncPrebuiltSkills(tenantKey, source.skillPrebuilt(botId));
            }
        }
        Duration modelTimeout = modelTimeoutOf(request);
        if (modelTimeout != null) {
            options.timeout(modelTimeout);
        }
        if (tenantKey != null && workspace.quota().enabled()) {
            // The write quota runs after the permission rail, the way the Python guard runs inside the write
            // entry: an approved write is still refused when the profile is full.
            Map<?, ?> routing = routingOf(request);
            EnterpriseWorkspace.Identity identity = new EnterpriseWorkspace.Identity(request.getUserId(),
                    textOfObject(routing == null ? null : routing.get("group_id")),
                    textOfObject(routing == null ? null : routing.get("bot_id")));
            options.addRail(new HarnessQuotaRail(agentWorkspace,
                    (agentWorkspaceDirectory, arguments) -> workspace.refusalForWrite(tenantKey, identity,
                            agentWorkspaceDirectory, arguments)));
        }
        AgentHandler agent = HarnessAgentFactory.buildHandler(toDefinition(profile), agentWorkspace, options.build(),
                lifecycle);
        return new CommandScopedAgentHandler(agent, runtimes, agentWorkspace);
    }

    /**
     * Writes a remembered decision to the layer it belongs to: {@code session_allow} to the session layer of
     * the conversation, {@code always_allow} to the user layer. The session layer is written through the
     * merge that keeps a session layer from holding an {@code ask} or a {@code deny}; the user layer through
     * the setter that keeps the tool in exactly one of its lists.
     *
     * @param remembered the decision the permission rail reported
     * @param layers the permission layers of the personal edition
     */
    private static void remember(HarnessOptions.RememberedPermission remembered, PermissionLayers layers) {
        String tool = remembered.toolName();
        if (tool == null || tool.isBlank()) {
            return;
        }
        try {
            if (HarnessPermissionRail.SESSION_ALLOW.equals(remembered.action())) {
                if (remembered.sessionId() == null || remembered.sessionId().isBlank()) {
                    return;
                }
                layers.mergeSessionOverlay(remembered.sessionId(), Map.of("allow_tools", List.of(tool)));
            } else if (HarnessPermissionRail.ALWAYS_ALLOW.equals(remembered.action())) {
                layers.setUserToolLevel(tool, "allow");
            }
        } catch (RuntimeException error) {
            // The call was allowed; a decision that could not be stored is asked for again next time.
            log.warn("remembered permission could not be written: action={} tool={}", remembered.action(), tool, error);
        }
    }

    /** Applies the react keys the harness has: the iteration cap and the task loop switch. */
    private static void applyReact(HarnessOptions.Builder options, Map<String, Object> react) {
        Object maxIterations = react.get("max_iterations");
        if (maxIterations instanceof Number number && number.intValue() > 0) {
            options.maxIterations(number.intValue());
        }
        Object taskLoop = react.get("enable_task_loop");
        if (taskLoop instanceof Boolean enabled) {
            options.taskLoop(enabled);
        }
    }

    /** @return the routing block the E2A handler put into the metadata, or {@code null} */
    private static Map<?, ?> routingOf(ServeRequest request) {
        return request.getMetadata() == null ? null
                : request.getMetadata().get("routing") instanceof Map<?, ?> values ? values : null;
    }

    /** A metadata value of any shape as text, empty when it carries none. */
    private static String textOfObject(Object value) {
        return value instanceof String text ? text : "";
    }

    /** A metadata value of the request as text, empty when the request carries none. */
    private static String textOf(ServeRequest request, String key) {
        Object value = request.getMetadata() == null ? null : request.getMetadata().get(key);
        return value instanceof String text ? text : "";
    }

    /**
     * Reads the enterprise instance of the request from the routing block the E2A handler put into the
     * metadata.
     *
     * @param request the request about to be processed
     * @return the bot id, the instance resource id, or {@code null} when the request names none
     */
    private static String botIdOf(ServeRequest request) {
        Object routing = request.getMetadata() == null ? null : request.getMetadata().get("routing");
        Object botId = routing instanceof Map<?, ?> values ? values.get("bot_id") : null;
        return botId instanceof String text && !text.isBlank() ? text : null;
    }

    /**
     * Reads the request timeout the E2A handler attached to the request, when the model came from an
     * enterprise template.
     *
     * @param request the request about to be processed
     * @return the timeout, or {@code null} when the request carries none
     */
    private static Duration modelTimeoutOf(ServeRequest request) {
        Object value = request.getMetadata() == null ? null
                : request.getMetadata().get(AgentServerHandler.MODEL_TIMEOUT_SECONDS_KEY);
        return value instanceof Number seconds && seconds.longValue() > 0 ? Duration.ofSeconds(seconds.longValue())
                : null;
    }

    /**
     * Reads the permission profile the E2A handler attached to the request, defaulting to the profile that
     * applies the built-in policy.
     *
     * @param request the request about to be processed
     * @return the profile name, never {@code null}
     */
    private static String permissionProfileOf(ServeRequest request) {
        Object value = request.getMetadata() == null ? null
                : request.getMetadata().get(SessionMetadata.PermissionSelection.KEY);
        return value instanceof String text && !text.isBlank() ? text
                : SessionMetadata.PermissionSelection.PROFILE_DEFAULT;
    }

    /**
     * Creates the E2A request handler. Its presence switches the protocol layer on.
     *
     * <p>The handler resolves the session storage per request: the identity triple of an HTTP request points
     * at the tenant's directories on the shared volume, every other request uses the fixed personal stores
     * (design D11, section 5.15). The registry, the session store and the agent home handed in here are the
     * personal edition's.
     *
     * @param store session storage of the personal edition
     * @param models model configuration reader
     * @param routing process-wide handler
     * @param orchestrator the SDK orchestrator
     * @param runtimes owner of the command runtimes whose foreground commands the interrupt RPC terminates
     * @param projects project registry a {@code session.create} consults to bind the session
     * @param properties startup parameters
     * @param lifecycle process owner of the Runner; drops the checkpoints of a deleted session
     * @param enterpriseOptions the enterprise configuration source, absent for the personal edition
     * @param workspace the workspace interface the {@code workspace.*} methods run on
     * @param permissionRequestHandler handler of the thirteen permission configuration RPCs
     * @return the request handler
     */
    @Bean
    @ConditionalOnMissingBean(E2ARequestHandler.class)
    public AgentServerHandler agentServerHandler(SessionStore store, YamlModelConfigReader models,
            RoutingAgentHandler routing, ServeOrchestrator orchestrator, CommandRuntimeRegistry runtimes,
            ProjectStore projects, AgentServerProperties properties, PooledCoreRunnerLifecycle lifecycle,
            ObjectProvider<EnterpriseAgentOptions> enterpriseOptions, EnterpriseWorkspace workspace,
            PermissionRequestHandler permissionRequestHandler) {
        Path agentHome = properties.resolveDataDirectory();
        // A deleted session also drops its Core checkpoints, which Core keeps after a run ends.
        return new AgentServerHandler(store, models, routing, orchestrator, runtimes,
                agentHome.resolve("workspace"), agentHome, projects, new ConfigRequestHandler(models),
                lifecycle::releaseSession, enterpriseOptions.getIfAvailable(), workspace,
                permissionRequestHandler);
    }

    /**
     * Creates the workspace interface the {@code workspace.*} methods run on. It serves the personal profile
     * of requests without an identity and the profile of the tenant of every other request; the quota and the
     * usage reporting are on for the enterprise edition only.
     *
     * @param edition the edition the process runs
     * @param gateway the gateway database access, which receives the usage reports
     * @param properties startup parameters, for the data directory
     * @return the workspace interface
     */
    /**
     * Applies the gateway's logging configuration to this process while the context assembles, so the level
     * the console set survives a Pod rebuild. The personal edition keeps its configured level.
     *
     * @param edition the edition the process runs
     * @param gateway the gateway database access
     * @return the applier, applied once the bean is initialised
     */
    /**
     * Registers the filter that identifies the TLS peer by its certificate fingerprint, when the deployment
     * enables the link mTLS (design D9). It runs first over the protocol paths of the e2a ingress; with the
     * mode off it passes every request through.
     *
     * @return the filter registration
     */
    @Bean
    @ConditionalOnMissingBean(LinkMtlsFilter.class)
    public FilterRegistrationBean<LinkMtlsFilter> linkMtlsFilter() {
        FilterRegistrationBean<LinkMtlsFilter> registration =
                new FilterRegistrationBean<>(new LinkMtlsFilter(LinkMtlsProfile.load(System::getenv)));
        registration.addUrlPatterns("/api/v1/*");
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    @Bean(initMethod = "applyNow")
    @ConditionalOnMissingBean(EnterpriseLoggingApplier.class)
    public EnterpriseLoggingApplier enterpriseLoggingApplier(EnterpriseEdition edition, GatewayAccess gateway) {
        return new EnterpriseLoggingApplier(edition, gateway);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(EnterpriseWorkspace.class)
    public EnterpriseWorkspace enterpriseWorkspace(EnterpriseEdition edition, GatewayAccess gateway,
            AgentServerProperties properties) {
        return new EnterpriseWorkspace(properties.resolveDataDirectory(), edition, gateway, System::getenv);
    }

    /**
     * Returns the workspace the E2A handler attached to the request, or the process workspace when the request
     * carries none.
     *
     * @param request the request about to be processed
     * @param fallback the process workspace
     * @return the workspace directory
     */
    private static Path workspaceOf(ServeRequest request, Path fallback) {
        Object directory = request.getMetadata() == null ? null : request.getMetadata().get("workspace_dir");
        return directory instanceof String text && !text.isBlank() ? Path.of(text) : fallback;
    }

    private static LlmModelCatalog.ModelDefinition toDefinition(ModelProfile profile) {
        return new LlmModelCatalog.ModelDefinition(profile.provider(), profile.apiKey(), profile.apiBase(),
                profile.modelName(), profile.verifySsl());
    }
}
