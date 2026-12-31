/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.runtime.cron.CronJobMethodDispatcher;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessLifecycleConfiguration;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessMcpServers;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseIdentityStore;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseSkillAuthorization;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.LinkMtlsProfile;
import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.rails.ExtensionConfigDebugRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessQuotaRail;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;
import com.openjiuwen.service.e2a.ingress.GatewayInternalToken;
import com.openjiuwen.service.heartbeat.HeartbeatJobMethodHandler;
import com.openjiuwen.service.server.agent.A4PEventPublisher;
import com.openjiuwen.service.server.agent.A4PRequestHandler;
import com.openjiuwen.service.server.agent.AgentServerExtensions;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.ConfigRequestHandler;
import com.openjiuwen.service.server.agent.DotEnv;
import com.openjiuwen.service.server.agent.EquippedAgentFactory;
import com.openjiuwen.service.server.agent.LifecycleInterruptHandler;
import com.openjiuwen.service.server.agent.ModelProfile;
import com.openjiuwen.service.server.agent.PermissionLayers;
import com.openjiuwen.service.server.agent.PermissionRequestHandler;
import com.openjiuwen.service.server.agent.PooledTurnFactory;
import com.openjiuwen.service.server.agent.ProjectRequestHandler;
import com.openjiuwen.service.server.agent.RoutingAgentHandler;
import com.openjiuwen.service.server.agent.SilentAgentRun;
import com.openjiuwen.service.server.agent.SilentAgentRunner;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.agent.TurnEquipmentResolver;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SkillStores;
import com.openjiuwen.service.server.extension.SourceConfigs;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.mcp.McpMarket;
import com.openjiuwen.service.server.mcp.McpOAuth;
import com.openjiuwen.service.server.mcp.McpPackageConnections;
import com.openjiuwen.service.server.mcp.McpRequestHandler;
import com.openjiuwen.service.server.mcp.McpServerCatalog;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionPaths;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.server.skill.BuiltinSkills;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillRequestHandler;
import com.openjiuwen.service.server.skill.SkillStore;
import com.openjiuwen.service.server.skill.UploadedPackages;
import com.openjiuwen.service.server.skill.generate.KnowledgeSkillMethods;
import com.openjiuwen.service.server.skill.generate.RebuildSkillMethods;
import com.openjiuwen.service.server.skill.market.HubSkillMethods;
import com.openjiuwen.service.server.skill.market.OnlineSkillMethods;
import com.openjiuwen.service.server.skill.source.SourceSkillMethods;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Assembles the AgentServer instance on top of the service SDK.
 *
 * <p>The SDK's own auto-configurations, reached through the {@code agent-service-app} dependency, provide the
 * orchestrator, the stream registry and the lifecycle management; this class only adds what is specific to the
 * instance: the session store, the model configuration, the skills and the MCP connections, the routing
 * handler and the E2A request handler. The REST ingress of the SDK is switched
 * off by this application's {@code application.yml}, so the only ingress is the E2A protocol layer.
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
     * Creates the process-wide A4P runtime of the AgentServer.
     *
     * @param properties startup parameters, for the configuration directory
     * @param serverPush provider of the E2A server push registry
     * @return the A4P runtime
     * @since 2026-12-30
     */
    @Bean
    @ConditionalOnMissingBean(A4PRuntime.class)
    public A4PRuntime a4pRuntime(AgentServerProperties properties,
            ObjectProvider<E2AServerPush> serverPush) {
        Path configFile = properties.resolveConfigFile();
        Path configDir = configFile.getParent() == null ? properties.resolveDataDirectory() : configFile.getParent();
        return new A4PRuntime(configDir, Clock.systemUTC(),
                new A4PEventPublisher(serverPush.getIfAvailable()));
    }

    /**
     * Creates the handler of the A4P User Authorizer RPCs.
     *
     * @param runtime the A4P runtime
     * @param enterpriseOptions provider of the enterprise configuration source
     * @param edition the edition switch
     * @param permissionLayers the personal permission layers
     * @param properties startup parameters, for the configuration file
     * @return the A4P request handler
     * @since 2026-12-30
     */
    @Bean
    @ConditionalOnMissingBean(A4PRequestHandler.class)
    public A4PRequestHandler a4pRequestHandler(A4PRuntime runtime,
            ObjectProvider<EnterpriseAgentOptions> enterpriseOptions, EnterpriseEdition edition,
            PermissionLayers permissionLayers, AgentServerProperties properties) {
        return new A4PRequestHandler(runtime, enterpriseOptions.getIfAvailable(), edition, permissionLayers,
                properties.resolveConfigFile());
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
     * Creates the resolver of the directories that hold the skills and MCP servers of a request.
     *
     * @param properties startup parameters
     * @return the resolver
     */
    @Bean
    @ConditionalOnMissingBean(ExtensionPathResolver.class)
    public ExtensionPathResolver extensionPathResolver(AgentServerProperties properties) {
        return new ExtensionPathResolver(properties.resolveDataDirectory());
    }

    /**
     * Extracts the skills shipped with this server and creates the factory of the skill stores.
     *
     * <p>The shipped skills get a directory of their own, because the Python kernel keeps a different skill of the
     * same name in the shared one. Skills an administrator copied to {@code <data>/skills} stay usable; nothing
     * writes there.
     *
     * <p>A failed extraction, for example on a read-only volume, is reported and does not stop the instance: only the
     * creation of skills in a conversation needs the shipped skill, and every other function works without it.
     *
     * @param paths resolves the managed directory of a request
     * @param properties startup parameters
     * @return the factory
     */
    @Bean
    @ConditionalOnMissingBean(SkillStores.class)
    public SkillStores skillStores(ExtensionPathResolver paths, AgentServerProperties properties) {
        Path dataDirectory = properties.resolveDataDirectory();
        Path builtin = dataDirectory.resolve("agent").resolve("skills-java");
        try {
            BuiltinSkills.extractTo(builtin);
        } catch (UncheckedIOException error) {
            log.warn("Could not extract the builtin skills to {}", builtin, error);
        }
        return new SkillStores(paths, builtin, dataDirectory.resolve("skills"));
    }

    /**
     * Creates the owner of the MCP connections of every session.
     *
     * <p>The turns use the connections through the routing handler, which depends on this bean, so the context closes
     * the connections after it has stopped the turns.
     *
     * @param lifecycle owner of the Runner. It installs the audited MCP clients, and naming it here makes the
     *     connections close before the Runner stops
     * @return the owner
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(McpConnections.class)
    public McpConnections mcpConnections(PooledCoreRunnerLifecycle lifecycle) {
        lifecycle.installMcpClientProviders();
        return new McpConnections();
    }

    /**
     * Creates the issuer of the tokens the WebUI downloads delivered files with. The secret is shared with the file
     * server of the Python WebUI through the configuration directory of the data directory.
     *
     * @param properties startup parameters
     * @return the issuer
     */
    @Bean
    @ConditionalOnMissingBean(FileDownloadTokens.class)
    public FileDownloadTokens fileDownloadTokens(AgentServerProperties properties) {
        return new FileDownloadTokens(properties.resolveDataDirectory().resolve("config"), System::getenv);
    }

    /**
     * Creates the handler of the skill RPCs. The WebUI shows the names of skills as they are answered, so they follow
     * the language of {@code locale.get_conf}, read at every request.
     *
     * @param stores builds the skill store of a request
     * @param configuration answers the configured language
     * @param tokens resolves the token of a package the agent delivered
     * @param groups the RPCs of the markets, the sources and the silent runs
     * @return the handler
     */
    @Bean
    @ConditionalOnMissingBean(SkillRequestHandler.class)
    public SkillRequestHandler skillRequestHandler(SkillStores stores, ConfigRequestHandler configuration,
            FileDownloadTokens tokens, List<SkillMethods> groups) {
        return new SkillRequestHandler(request -> stores.of(request).inLanguage(String.valueOf(
                configuration.getLocale(request).getResult().get("preferred_language"))), tokens,
                UploadedPackages.of(System::getenv), groups);
    }

    /**
     * Creates the access to SwarmSkills Hub, the store of the connectors and one of the skill markets.
     *
     * @param properties startup parameters, for the {@code .env} file
     * @return the access
     */
    @Bean
    @ConditionalOnMissingBean(HubAccess.class)
    public HubAccess hubAccess(AgentServerProperties properties) {
        return HubAccess.of(environment(properties));
    }

    /**
     * Creates the downloader of packages.
     *
     * @return the downloader
     */
    @Bean
    @ConditionalOnMissingBean(ArtifactDownloads.class)
    public ArtifactDownloads artifactDownloads() {
        return new ArtifactDownloads();
    }

    /**
     * Creates the lookup of the sources an administrator configured. The personal edition has none.
     *
     * @param options the enterprise configuration source, absent for the personal edition
     * @return the lookup
     */
    @Bean
    @ConditionalOnMissingBean(SourceConfigs.class)
    public SourceConfigs sourceConfigs(ObjectProvider<EnterpriseAgentOptions> options) {
        return request -> optionsOf(options, request)
                .map(configured -> configured.sourceConfig(request.tenantIdentity().botId())).orElse(List.of());
    }

    /**
     * As for a chat turn, a request that names an Agent reads the template past its cache.
     *
     * @param options the enterprise configuration source, absent for the personal edition
     * @param request the request that consults the configuration
     * @return the configuration source for the request, empty without a source or without a tenant
     */
    private static Optional<EnterpriseAgentOptions> optionsOf(ObjectProvider<EnterpriseAgentOptions> options,
            E2ARequestContext request) {
        EnterpriseAgentOptions configured = options.getIfAvailable();
        if (configured == null || request.tenantIdentity() == null) {
            return Optional.empty();
        }
        return Optional.of(EnterpriseIdentityStore.namesAnAgent(request.metadata())
                ? configured.forAgentIdentity() : configured);
    }

    /**
     * Creates the runner of the agent for requests that are no conversation.
     *
     * @param handler the request handler, resolved at the first run because it depends on the skill RPCs
     * @return the runner
     */
    @Bean
    @ConditionalOnMissingBean(SilentAgentRun.class)
    public SilentAgentRun silentAgentRun(ObjectProvider<AgentServerHandler> handler) {
        return new SilentAgentRunner(handler::getObject);
    }

    /**
     * Creates the RPCs of the skill market of SwarmSkills Hub.
     *
     * @param hub access to the hub
     * @param properties startup parameters, for the {@code .env} file
     * @return the RPCs
     */
    @Bean
    @ConditionalOnMissingBean(HubSkillMethods.class)
    public HubSkillMethods hubSkillMethods(HubAccess hub, AgentServerProperties properties) {
        return new HubSkillMethods(hub, environment(properties));
    }

    /**
     * Creates the check of the secret the gateway shows on its connection before it may complete an OAuth login.
     *
     * @param properties startup parameters, for the {@code .env} file
     * @return the check
     */
    @Bean
    @ConditionalOnMissingBean(GatewayInternalToken.class)
    public GatewayInternalToken gatewayInternalToken(AgentServerProperties properties) {
        return new GatewayInternalToken(environment(properties));
    }

    /**
     * Creates the RPCs of the search over several skill markets.
     *
     * @param hub the market of SwarmSkills Hub
     * @param downloads downloads packages
     * @param properties startup parameters, for the {@code .env} file
     * @return the RPCs
     */
    @Bean
    @ConditionalOnMissingBean(OnlineSkillMethods.class)
    public OnlineSkillMethods onlineSkillMethods(HubSkillMethods hub, ArtifactDownloads downloads,
            AgentServerProperties properties) {
        return new OnlineSkillMethods(hub, downloads, environment(properties));
    }

    /**
     * Creates the RPCs of the configured skill sources.
     *
     * @param configs the sources an administrator configured
     * @param downloads downloads packages
     * @param properties startup parameters, for the {@code .env} file
     * @param edition the edition the process runs
     * @return the RPCs
     */
    @Bean
    @ConditionalOnMissingBean(SourceSkillMethods.class)
    public SourceSkillMethods sourceSkillMethods(SourceConfigs configs, ArtifactDownloads downloads,
            AgentServerProperties properties, EnterpriseEdition edition) {
        return new SourceSkillMethods(configs, downloads, environment(properties), edition);
    }

    /**
     * Creates the RPC that makes a skill from a document.
     *
     * @param agent runs the agent without a conversation
     * @return the RPC
     */
    @Bean
    @ConditionalOnMissingBean(KnowledgeSkillMethods.class)
    public KnowledgeSkillMethods knowledgeSkillMethods(SilentAgentRun agent) {
        return new KnowledgeSkillMethods(agent);
    }

    /**
     * Creates the RPCs that rebuild a skill with its collected experience.
     *
     * @param agent runs the agent without a conversation
     * @return the RPCs
     */
    @Bean
    @ConditionalOnMissingBean(RebuildSkillMethods.class)
    public RebuildSkillMethods rebuildSkillMethods(SilentAgentRun agent) {
        return new RebuildSkillMethods(agent);
    }

    /**
     * Creates the login of connectors that use OAuth.
     *
     * @param paths resolves the directories of a tenant
     * @return the login
     */
    @Bean
    @ConditionalOnMissingBean(McpOAuth.class)
    public McpOAuth mcpOAuth(ExtensionPathResolver paths) {
        return new McpOAuth(paths, Clock.systemUTC());
    }

    /**
     * Creates the part that connects packaged connectors.
     *
     * @param connections owner of the MCP connections
     * @param oauth login of the packages that use OAuth
     * @param properties startup parameters, for the {@code .env} file
     * @return the part
     */
    @Bean
    @ConditionalOnMissingBean(McpPackageConnections.class)
    public McpPackageConnections mcpPackageConnections(McpConnections connections, McpOAuth oauth,
            AgentServerProperties properties) {
        return new McpPackageConnections(connections, oauth, environment(properties));
    }

    /**
     * Creates the connector store.
     *
     * @param hub access to the hub
     * @param downloads downloads packages
     * @param sources the sources an administrator configured
     * @param properties startup parameters, for the {@code .env} file
     * @param options the enterprise configuration source, absent for the personal edition
     * @return the store
     */
    @Bean
    @ConditionalOnMissingBean(McpMarket.class)
    public McpMarket mcpMarket(HubAccess hub, ArtifactDownloads downloads, SourceConfigs sources,
            AgentServerProperties properties, ObjectProvider<EnterpriseAgentOptions> options) {
        return new McpMarket(hub, downloads, sources, environment(properties), request -> optionsOf(options, request)
                .map(configured -> configured.mcpServers(request.tenantIdentity().botId())).orElse(List.of()));
    }

    /**
     * What the handler of the MCP RPCs needs for the packages of the connector store.
     *
     * @param market the connector store
     * @param packaged connects packages
     * @param oauth login of packages that use OAuth
     */
    record McpPackageServices(McpMarket market, McpPackageConnections packaged, McpOAuth oauth) {
    }

    /**
     * Collects the services for the packages of the connector store.
     *
     * @param market the connector store
     * @param packaged connects packages
     * @param oauth login of packages that use OAuth
     * @return the three services
     */
    @Bean
    McpPackageServices mcpPackageServices(McpMarket market, McpPackageConnections packaged, McpOAuth oauth) {
        return new McpPackageServices(market, packaged, oauth);
    }

    /**
     * Creates the handler of the MCP RPCs.
     *
     * @param paths resolves the directories of a request
     * @param connections owner of the MCP connections
     * @param properties startup parameters, for the {@code .env} file
     * @param packages the services for the packages of the connector store
     * @return the handler
     */
    @Bean
    @ConditionalOnMissingBean(McpRequestHandler.class)
    public McpRequestHandler mcpRequestHandler(ExtensionPathResolver paths, McpConnections connections,
            AgentServerProperties properties, McpPackageServices packages) {
        return new McpRequestHandler(paths, environment(properties), connections, packages.market(),
                packages.packaged(), packages.oauth());
    }

    /**
     * Creates the resolver of the skills and MCP servers of a turn. It reads the storage of the request's user at every
     * turn, so a change on the skills or MCP page applies from the next message on.
     *
     * @param stores builds the skill store of a request
     * @param paths resolves the directories of a request
     * @param properties startup parameters, for the {@code .env} file
     * @param packaged finds the servers and skills of connected packages
     * @return the resolver
     */
    @Bean
    @ConditionalOnMissingBean(TurnEquipmentResolver.class)
    public TurnEquipmentResolver turnEquipmentResolver(SkillStores stores, ExtensionPathResolver paths,
            AgentServerProperties properties, McpPackageConnections packaged) {
        Function<String, String> environment = environment(properties);
        return (request, mcpNames) -> {
            SkillStore skills = stores.of(request);
            ExtensionPaths own = paths.resolve(request);
            List<McpServerSpec> servers = new ArrayList<>();
            if (!mcpNames.isEmpty()) {
                servers.addAll(new McpServerCatalog(own, environment).resolve(mcpNames));
                servers.addAll(packaged.servers(own, mcpNames));
            }
            List<Path> directories = new ArrayList<>(skills.searchDirectories());
            directories.addAll(packaged.skillDirectories(own));
            return new TurnEquipment(directories, skills.disabledNames(), own.scope(), servers,
                    mcpNames);
        };
    }

    /**
     * The environment the definitions of MCP servers refer to: that of the process, then the {@code .env} file of the
     * gateway, as for the model configuration.
     *
     * @param properties the startup parameters that name the {@code .env} file of the gateway
     * @return the environment the definitions of MCP servers refer to
     */
    private static Function<String, String> environment(AgentServerProperties properties) {
        DotEnv dotenv = new DotEnv(properties.resolveConfigFile().getParent().resolve(".env"));
        return name -> {
            String value = System.getenv(name);
            return value != null && !value.isBlank() ? value : dotenv.get(name);
        };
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
     * <p>Each turn runs on an agent built from the model, the skills and the MCP servers the request resolved to,
     * in the workspace of its session. The personal edition builds a fresh agent for every turn and releases it when
     * the turn ends; the enterprise edition borrows one from the {@link AgentPool} unless the turn uses MCP servers of
     * its user, see {@link PooledTurnFactory}. The command runtime an agent borrows and its use of the MCP connections
     * are released with the agent.
     * <p>An enterprise request assembles its agent with the configuration the instance resolved to: the MCP
     * servers and the permission policy of its templates replace the local ones, and the timeout of its model
     * template replaces the default request time. The MCP servers a user selected for the session are added to those of
     * the templates. A request without an enterprise configuration assembles the agent as before.
     *
     * @param lifecycle process owner of the Runner, provided by {@link HarnessLifecycleConfiguration}
     * @param connections owner of the MCP connections
     * @param properties startup parameters, for the process workspace
     * @param enterpriseOptions the enterprise configuration source, absent for the personal edition
     * @param pool the pool that lends agents to requests
     * @param workspace the workspace interface, which installs prebuilt skills and checks the write quota
     * @param permissionLayers the permission layers the agents of the requests are built with
     * @param sourceSkills access to the skill sources, for prebuilt skills that name one
     * @param packaged connects the servers of a turn and renews the login of a package once
     * @param cronBackendProvider provider of the cron tool backend, absent when cron is disabled
     * @param a4pRuntime the A4P runtime bound to turns, may be {@code null}
     * @return the routing handler
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentHandler.class)
    public RoutingAgentHandler routingAgentHandler(PooledCoreRunnerLifecycle lifecycle,
            McpConnections connections, AgentServerProperties properties,
            ObjectProvider<EnterpriseAgentOptions> enterpriseOptions, AgentPool pool, EnterpriseWorkspace workspace,
            PermissionLayers permissionLayers, SourceSkillMethods sourceSkills, McpPackageConnections packaged,
            ObjectProvider<HarnessCronBackend> cronBackendProvider, A4PRuntime a4pRuntime) {
        EnterpriseAgentOptions enterprise = enterpriseOptions.getIfAvailable(() -> EnterpriseAgentOptions.EMPTY);
        HarnessCronBackend cronBackend = cronBackendProvider.getIfAvailable();
        return new RoutingAgentHandler(new PooledTurnFactory(pool, new EquippedAgentFactory(packaged::acquire,
                request -> templateServers(connections, enterprise, request),
                properties.resolveDataDirectory().resolve("workspace"),
                (options, request, agentWorkspace) -> {
                    applyInstance(options, request, agentWorkspace, enterprise, workspace, permissionLayers,
                            sourceSkills, properties.resolveDataDirectory());
                    if (cronBackend != null) {
                        options.cronTools(cronBackend, cronContextOf(request));
                    }
                    if (a4pRuntime != null) {
                        options.a4pRuntime(a4pRuntime);
                    }
                },
                (profile, agentWorkspace, options) ->
                        HarnessAgentFactory.buildHandler(toDefinition(profile), agentWorkspace, options, lifecycle)),
                request -> settingsOf(request, botIdOf(request), enterprise)));
    }

    /**
     * Reads what an agent of a request is built from besides the model, the permission profile and the skills:
     * the react settings, the advanced switches, the permission policy and the model timeout of the instance the
     * request belongs to. Python reloads these on the agent in place; here a request whose settings differ from
     * the ones the agent of its slot was built with gets a rebuilt agent (design A2). MCP servers and skills are
     * read when the agent is built and are not part of this.
     *
     * @param request the request about to be served
     * @param botId the bot id of the instance, {@code null} for the personal edition
     * @param enterprise the enterprise configuration source
     * @return the settings of the instance the request belongs to
     */
    private static Map<String, Object> settingsOf(ServeRequest request, String botId,
            EnterpriseAgentOptions enterprise) {
        Map<String, Object> settings = new LinkedHashMap<>();
        if (botId != null) {
            EnterpriseAgentOptions source = EnterpriseIdentityStore.namesAnAgent(request.getMetadata())
                    ? enterprise.forAgentIdentity() : enterprise;
            settings.put("react", source.react(botId).orElse(null));
            settings.put("advanced", source.advancedConfig(botId));
            settings.put("permissions", source.permissionPolicy(botId).orElse(null));
        }
        settings.put("timeout", modelTimeoutOf(request));
        return Collections.unmodifiableMap(settings);
    }

    /**
     * Connects the MCP servers of the templates an enterprise instance is bound to. They belong to the tenant of the
     * request: agents of other tenants and instances in this process neither see nor share them.
     *
     * @param connections owner of the MCP connections
     * @param enterprise the enterprise configuration source
     * @param request the request of the turn
     * @return the servers that could be connected, none without a bot or without servers in its templates
     */
    private static McpLease templateServers(McpConnections connections, EnterpriseAgentOptions enterprise,
            ServeRequest request) {
        String botId = botIdOf(request);
        if (botId == null) {
            return McpLease.none();
        }
        boolean isAgentNamed = EnterpriseIdentityStore.namesAnAgent(request.getMetadata());
        EnterpriseAgentOptions source = isAgentNamed ? enterprise.forAgentIdentity() : enterprise;
        List<McpServerSpec> servers = new HarnessMcpServers().specs(source.mcpServers(botId));
        String tenantKey = textOf(request, AgentServerHandler.TENANT_KEY_KEY);
        return servers.isEmpty() ? McpLease.none() : connections.acquireAvailable(
                (isAgentNamed ? "agent-template\n" : "template\n") + tenantKey + "\n" + botId, servers);
    }

    /**
     * Applies the configuration of the instance a request names: the enterprise instance of a request that
     * carries a bot, and the three permission layers of the personal edition otherwise.
     *
     * @param options the options of the agent about to be built
     * @param request the request of the turn
     * @param agentWorkspace the directory the agent works in
     * @param enterprise the enterprise configuration source, {@link EnterpriseAgentOptions#EMPTY} for the
     *        personal edition
     * @param workspace the enterprise workspace service
     * @param permissionLayers the permission layers of the personal edition
     * @param sourceSkills access to the skill sources, for prebuilt skills that name one
     * @param dataDirectory the data directory of the process, which holds the sessions of the tenants
     */
    private static void applyInstance(HarnessOptions.Builder options, ServeRequest request, Path agentWorkspace,
            EnterpriseAgentOptions enterprise, EnterpriseWorkspace workspace, PermissionLayers permissionLayers,
            SourceSkillMethods sourceSkills, Path dataDirectory) {
        // An enterprise request keeps the default profile, as Python does: its permissions come from its
        // templates, not from a session-level full-access switch.
        boolean isFullAccess = SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS
                .equals(effectivePermissionProfile(request));
        String botId = botIdOf(request);
        String tenantKey = textOf(request, AgentServerHandler.TENANT_KEY_KEY);
        if (botId == null) {
            applyPersonalPermissions(options, permissionLayers, isFullAccess);
        } else {
            // The permission engine asks before a restricted tool runs. A session of the enterprise edition cannot
            // switch it off with a full-access choice: the permissions come from the templates of its instance.
            options.permissionPolicy(!isFullAccess);
            EnterpriseAgentOptions source = EnterpriseIdentityStore.namesAnAgent(request.getMetadata())
                    ? enterprise.forAgentIdentity() : enterprise;
            source.permissionPolicy(botId).ifPresent(options::externalPermissionPolicy);
            // The react template's data carries the harness settings the Java side has: the iteration cap,
            // the task loop switch and the limit after which an active skill expires. The remaining react keys
            // and the execution guard have no Java harness config item yet and stay loaded but unapplied.
            source.react(botId).ifPresent(react -> applyReact(options, react));
            options.extensionConfig(() -> source.extensionConfig(botId));
            if (ExtensionConfigDebugRail.isEnabled(System::getenv)) {
                options.addRail(new ExtensionConfigDebugRail());
            }
            applyAdvancedSwitches(options, source, botId);
            if (tenantKey != null && !tenantKey.isBlank() && source.hasConfig(botId)) {
                workspace.syncPrebuiltSkills(tenantKey, source.skillPrebuilt(botId),
                        sourceSkills.prebuiltDownload(source.sourceConfig(botId)));
            }
        }
        if (tenantKey != null && !tenantKey.isBlank()) {
            // The skill grants of an enterprise session live in the file of the session, where every process
            // that serves the tenant reads them; the gate itself is mounted only when the policy asks for it.
            options.skillGrantStore(EnterpriseSkillAuthorization.store(
                    () -> SessionPaths.enterprise(dataDirectory, tenantKey).sessionsRoot(),
                    () -> dataDirectory));
        }
        Duration modelTimeout = modelTimeoutOf(request);
        if (modelTimeout != null) {
            options.timeout(modelTimeout);
        }
        if (tenantKey != null && workspace.quota().isEnabled()) {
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
    }

    /**
     * Applies the three permission layers of the personal edition to the options of an agent.
     *
     * @param options the options of the agent about to be built
     * @param permissionLayers the permission layers of the personal edition
     * @param isFullAccess whether the session chose full access
     */
    private static void applyPersonalPermissions(HarnessOptions.Builder options, PermissionLayers permissionLayers,
            boolean isFullAccess) {
        // The personal edition composes the policy of every tool call from the three layers, so a change to
        // one of the files applies without a rebuild. A session that chose full access runs with the engine
        // off, whatever the layers say: the choice is the session's and nothing below it lifts it.
        options.permissionPolicyFactory(sessionId -> {
            Map<String, Object> effective = new LinkedHashMap<>(permissionLayers.effective(sessionId));
            if (!isFullAccess) {
                return effective;
            }
            effective.put("enabled", false);
            return effective;
        });
        // A decision the user asked to be remembered is written to the layer it belongs to at the moment
        // the allowed call resumes, so the next call of the same tool is not asked about again.
        options.permissionDecisionSink(remembered -> remember(remembered, permissionLayers));
    }

    /**
     * Passes on the advanced switches the harness options carry: progressive tools and KV cache affinity. Only the
     * affinity has an effect; {@link HarnessOptions#progressiveToolEnabled()} tells why the other one has none yet.
     * The optimize and A4P switches stay loaded in the resolved result but have no harness consumer yet.
     *
     * @param options the options of the agent about to be built
     * @param source the enterprise configuration source
     * @param botId the bot id of the enterprise instance
     */
    private static void applyAdvancedSwitches(HarnessOptions.Builder options, EnterpriseAgentOptions source,
            String botId) {
        Map<String, Boolean> advanced = source.advancedConfig(botId);
        Boolean isProgressiveToolEnabled = advanced.get("progressive_tool_enabled");
        if (isProgressiveToolEnabled != null) {
            options.progressiveToolEnabled(isProgressiveToolEnabled);
        }
        Boolean isKvCacheAffinityEnabled = advanced.get("enable_kv_cache_affinity");
        if (isKvCacheAffinityEnabled != null) {
            options.kvCacheAffinityEnabled(isKvCacheAffinityEnabled);
        }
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

    /**
     * Applies the react keys the harness has: the iteration cap and the task loop switch.
     *
     * @param options the builder that receives the react keys
     * @param react the react block of the configuration
     */
    private static void applyReact(HarnessOptions.Builder options, Map<String, Object> react) {
        Object maxIterations = react.get("max_iterations");
        if (maxIterations instanceof Number number && number.intValue() > 0) {
            options.maxIterations(number.intValue());
        }
        Object taskLoop = react.get("enable_task_loop");
        if (taskLoop instanceof Boolean isEnabled) {
            options.taskLoop(isEnabled);
        }
        Object staleInvokeLimit = react.get("skill_stale_invoke_limit");
        if (staleInvokeLimit instanceof Number limit) {
            options.skillStaleInvokeLimit(limit.intValue());
        }
    }

    /**
     * Returns the routing block the E2A handler put into the metadata, or {@code null}.
     *
     * @param request the request whose metadata is read
     * @return the routing block the E2A handler put into the metadata, or {@code null}
     */
    private static Map<?, ?> routingOf(ServeRequest request) {
        return request.getMetadata() == null ? null
                : request.getMetadata().get("routing") instanceof Map<?, ?> values ? values : null;
    }

    /**
     * A metadata value of any shape as text, empty when it carries none.
     *
     * @param value the metadata value that is read
     * @return the value as text, empty when it carries none
     */
    private static String textOfObject(Object value) {
        return value instanceof String text ? text : "";
    }

    /**
     * A metadata value of the request as text, empty when the request carries none.
     *
     * @param request the request whose metadata is read
     * @param key the key of the metadata value
     * @return the metadata value as text, empty when the request carries none
     */
    private static String textOf(ServeRequest request, String key) {
        Object value = request.getMetadata() == null ? null : request.getMetadata().get(key);
        return value instanceof String text ? text : "";
    }

    /**
     * Reads the permission profile the E2A handler attached to the request, defaulting to the profile that
     * applies the built-in policy.
     *
     * @param request the request about to be processed
     * @return the profile of the session
     */
    private static String permissionProfileOf(ServeRequest request) {
        Object value = request.getMetadata() == null ? null
                : request.getMetadata().get(SessionMetadata.PermissionSelection.KEY);
        return value instanceof String text && !text.isBlank() ? text
                : SessionMetadata.PermissionSelection.PROFILE_DEFAULT;
    }

    /**
     * Builds the cron tool context of one chat turn: the ingress channel, the session, the routing identity
     * and the execution mode the turn runs with.
     *
     * @param request the turn's serve request
     * @return cron tool context
     */
    private static HarnessCronContext cronContextOf(ServeRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (request.getMetadata() != null) {
            metadata.putAll(request.getMetadata());
        }
        String userId = request.getUserId() == null ? "" : request.getUserId().trim();
        if ("anonymous".equals(userId)) {
            userId = "";
        }
        metadata.put("user_id", userId);
        String channel = String.valueOf(metadata.getOrDefault("channel_id", "web")).trim();
        if (channel.isEmpty() || "default".equals(channel)) {
            channel = "web";
        }
        String mode = String.valueOf(metadata.getOrDefault("mode", "")).trim();
        if (mode.isEmpty()) {
            mode = "agent";
        }
        String sessionId = request.getConversationId() == null ? "" : request.getConversationId();
        return new HarnessCronContext(channel, sessionId, metadata, mode);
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
     * Groups the parts that deal with skills and MCP servers for the E2A request handler.
     *
     * @param paths resolves the directories of a request
     * @param skills handler of the skill RPCs
     * @param mcp handler of the MCP RPCs
     * @param equipment resolver of the skills and MCP servers of a turn
     * @param tokens issuer of the download tokens
     * @return the parts
     */
    @Bean
    @ConditionalOnMissingBean(AgentServerExtensions.class)
    public AgentServerExtensions agentServerExtensions(ExtensionPathResolver paths, SkillRequestHandler skills,
            McpRequestHandler mcp, TurnEquipmentResolver equipment, FileDownloadTokens tokens) {
        return new AgentServerExtensions(paths, skills, mcp, equipment, tokens);
    }

    /**
     * The permission profile an agent is built with. A request of the enterprise edition keeps the default
     * profile: Python's enterprise runtime does not let a session select {@code full_access}, so the
     * permissions of its templates always apply. A personal-edition request keeps its session choice.
     *
     * @param request the request about to be processed
     * @return the effective profile
     */
    static String effectivePermissionProfile(ServeRequest request) {
        String tenantKey = textOf(request, AgentServerHandler.TENANT_KEY_KEY);
        if (tenantKey != null && !tenantKey.isBlank()) {
            return SessionMetadata.PermissionSelection.PROFILE_DEFAULT;
        }
        return permissionProfileOf(request);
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
     * @param projects project registry a {@code session.create} consults to bind the session
     * @param properties startup parameters
     * @param lifecycle process owner of the Runner; drops the checkpoints of a deleted session
     * @param enterpriseOptions the enterprise configuration source, absent for the personal edition
     * @param workspace the workspace interface the {@code workspace.*} methods run on
     * @param permissionRequestHandler handler of the thirteen permission configuration RPCs
     * @param extensions skills and MCP servers
     * @param pool the pool that lends agents to the requests of the enterprise edition
     * @param cronDispatcher dispatcher of {@code cron.job.*}, absent when cron is disabled
     * @param heartbeatHandler handler of {@code heartbeat.job.*}, absent when heartbeat is disabled
     * @param a4pHandler handler of the A4P authorization RPCs, absent when A4P is disabled
     * @return the request handler
     */
    @Bean
    @ConditionalOnMissingBean(E2ARequestHandler.class)
    public AgentServerHandler agentServerHandler(SessionStore store, YamlModelConfigReader models,
            RoutingAgentHandler routing, ServeOrchestrator orchestrator,
            ProjectStore projects, AgentServerProperties properties, PooledCoreRunnerLifecycle lifecycle,
            ObjectProvider<EnterpriseAgentOptions> enterpriseOptions, EnterpriseWorkspace workspace,
            PermissionRequestHandler permissionRequestHandler, AgentServerExtensions extensions, AgentPool pool,
            ObjectProvider<CronJobMethodDispatcher> cronDispatcher,
            ObjectProvider<HeartbeatJobMethodHandler> heartbeatHandler,
            ObjectProvider<A4PRequestHandler> a4pHandler) {
        Path agentHome = properties.resolveDataDirectory();

        // A deleted session also drops its Core checkpoints, which Core keeps after a run ends.
        return new AgentServerHandler(store, models, routing, orchestrator,
                agentHome.resolve("workspace"), agentHome, projects, new ConfigRequestHandler(models),
                lifecycle::releaseSession, enterpriseOptions.getIfAvailable(), workspace,
                permissionRequestHandler, extensions, pool, cronDispatcher.getIfAvailable(),
                heartbeatHandler.getIfAvailable(), a4pHandler.getIfAvailable());
    }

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

    /**
     * Applies the gateway's logging configuration to this process while the context assembles, so the level
     * the console set survives a Pod rebuild. The personal edition keeps its configured level.
     *
     * @param edition the edition the process runs
     * @param gateway the gateway database access
     * @return the applier, applied once the bean is initialised
     */
    @Bean(initMethod = "applyNow")
    @ConditionalOnMissingBean(EnterpriseLoggingApplier.class)
    public EnterpriseLoggingApplier enterpriseLoggingApplier(EnterpriseEdition edition, GatewayAccess gateway) {
        return new EnterpriseLoggingApplier(edition, gateway);
    }

    /**
     * Reads the workspace quota policies when the process starts, so that the first request does not wait
     * for the read.
     *
     * @param edition the edition the process runs
     * @param workspace the workspace whose quota reads the policies
     * @return the loader
     */
    @Bean(initMethod = "applyNow")
    @ConditionalOnMissingBean(EnterpriseQuotaPolicyLoader.class)
    public EnterpriseQuotaPolicyLoader enterpriseQuotaPolicyLoader(EnterpriseEdition edition,
            EnterpriseWorkspace workspace) {
        return new EnterpriseQuotaPolicyLoader(edition, workspace);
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
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(EnterpriseWorkspace.class)
    public EnterpriseWorkspace enterpriseWorkspace(EnterpriseEdition edition, GatewayAccess gateway,
            AgentServerProperties properties) {
        return new EnterpriseWorkspace(properties.resolveDataDirectory(), edition, gateway, System::getenv);
    }

    private static LlmModelCatalog.ModelDefinition toDefinition(ModelProfile profile) {
        return new LlmModelCatalog.ModelDefinition(profile.provider(), profile.apiKey(), profile.apiBase(),
                profile.modelName(), profile.isVerifySsl());
    }
}
