/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessLifecycleConfiguration;
import com.openjiuwen.service.adapters.agentcore.harness.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.server.agent.AgentServerExtensions;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.CommandRuntimeRegistry;
import com.openjiuwen.service.server.agent.ConfigRequestHandler;
import com.openjiuwen.service.server.agent.DotEnv;
import com.openjiuwen.service.server.agent.EquippedAgentFactory;
import com.openjiuwen.service.server.agent.LifecycleInterruptHandler;
import com.openjiuwen.service.server.agent.ModelProfile;
import com.openjiuwen.service.server.agent.ProjectRequestHandler;
import com.openjiuwen.service.server.agent.RoutingAgentHandler;
import com.openjiuwen.service.server.agent.TurnEquipmentResolver;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SkillStores;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.mcp.McpRequestHandler;
import com.openjiuwen.service.server.mcp.McpServerCatalog;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.server.skill.BuiltinSkills;
import com.openjiuwen.service.server.skill.SkillRequestHandler;
import com.openjiuwen.service.server.skill.SkillStore;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/**
 * Assembles the AgentServer instance on top of the service SDK.
 *
 * <p>The SDK's own auto-configurations, reached through the {@code agent-service-app} dependency, provide the
 * orchestrator, the stream registry and the lifecycle management; this class only adds what is specific to the
 * instance: the session store, the model configuration, the registry of the agents' command runtimes, the skills
 * and the MCP connections, the routing handler and the E2A request handler. The REST ingress of the SDK is switched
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
     * @return the handler
     */
    @Bean
    @ConditionalOnMissingBean(SkillRequestHandler.class)
    public SkillRequestHandler skillRequestHandler(SkillStores stores, ConfigRequestHandler configuration,
            FileDownloadTokens tokens) {
        return new SkillRequestHandler(request -> stores.of(request).inLanguage(String.valueOf(
                configuration.getLocale(request).getResult().get("preferred_language"))), tokens);
    }

    /**
     * Creates the handler of the MCP RPCs.
     *
     * @param paths resolves the directories of a request
     * @param connections owner of the MCP connections
     * @param properties startup parameters, for the {@code .env} file
     * @return the handler
     */
    @Bean
    @ConditionalOnMissingBean(McpRequestHandler.class)
    public McpRequestHandler mcpRequestHandler(ExtensionPathResolver paths, McpConnections connections,
            AgentServerProperties properties) {
        return new McpRequestHandler(paths, environment(properties), connections);
    }

    /**
     * Creates the resolver of the skills and MCP servers of a turn. It reads the storage of the request's user at every
     * turn, so a change on the skills or MCP page applies from the next message on.
     *
     * @param stores builds the skill store of a request
     * @param paths resolves the directories of a request
     * @param properties startup parameters, for the {@code .env} file
     * @return the resolver
     */
    @Bean
    @ConditionalOnMissingBean(TurnEquipmentResolver.class)
    public TurnEquipmentResolver turnEquipmentResolver(SkillStores stores, ExtensionPathResolver paths,
            AgentServerProperties properties) {
        Function<String, String> environment = environment(properties);
        return (request, mcpNames) -> {
            SkillStore skills = stores.of(request);
            ExtensionPaths own = paths.resolve(request);
            List<McpServerSpec> servers = mcpNames.isEmpty() ? List.of()
                    : new McpServerCatalog(own, environment).resolve(mcpNames);
            return new TurnEquipment(skills.searchDirectories(), skills.disabledNames(), own.scope(), servers);
        };
    }

    /**
     * The environment the definitions of MCP servers refer to: that of the process, then the {@code .env} file of the
     * gateway, as for the model configuration.
     */
    private static Function<String, String> environment(AgentServerProperties properties) {
        DotEnv dotenv = new DotEnv(properties.resolveConfigFile().getParent().resolve(".env"));
        return name -> {
            String value = System.getenv(name);
            return value != null && !value.isBlank() ? value : dotenv.get(name);
        };
    }

    /**
     * Creates the process-wide handler the SDK orchestrator talks to.
     *
     * <p>Each request gets its own agent, built from the model, the skills and the MCP servers the request resolved
     * to in the workspace of its session and stopped when the request ends. The command runtime the agent borrows and
     * its use of the MCP connections are released with it.
     *
     * @param lifecycle process owner of the Runner, provided by {@link HarnessLifecycleConfiguration}
     * @param runtimes owner of the command runtimes
     * @param connections owner of the MCP connections
     * @param properties startup parameters, for the process workspace
     * @return the routing handler
     */
    @Bean
    @ConditionalOnMissingBean(AgentHandler.class)
    public RoutingAgentHandler routingAgentHandler(PooledCoreRunnerLifecycle lifecycle, CommandRuntimeRegistry runtimes,
            McpConnections connections, AgentServerProperties properties) {
        return new RoutingAgentHandler(new EquippedAgentFactory(connections::acquire, runtimes,
                properties.resolveDataDirectory().resolve("workspace"), (profile, workspace, options) ->
                HarnessAgentFactory.buildHandler(toDefinition(profile), workspace, options, lifecycle)));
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
     * @param extensions skills and MCP servers
     * @return the request handler
     */
    @Bean
    @ConditionalOnMissingBean(E2ARequestHandler.class)
    public AgentServerHandler agentServerHandler(SessionStore store, YamlModelConfigReader models,
            RoutingAgentHandler routing, ServeOrchestrator orchestrator, CommandRuntimeRegistry runtimes,
            ProjectStore projects, AgentServerProperties properties, AgentServerExtensions extensions) {
        Path agentHome = properties.resolveDataDirectory();
        return new AgentServerHandler(store, models, routing, orchestrator, runtimes,
                agentHome.resolve("workspace"), agentHome, projects, new ConfigRequestHandler(models), extensions);
    }

    private static LlmModelCatalog.ModelDefinition toDefinition(ModelProfile profile) {
        return new LlmModelCatalog.ModelDefinition(profile.provider(), profile.apiKey(), profile.apiBase(),
                profile.modelName(), profile.verifySsl());
    }
}
