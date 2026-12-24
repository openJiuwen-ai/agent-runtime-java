/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessLifecycleConfiguration;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.agent.CommandRuntimeRegistry;
import com.openjiuwen.service.server.agent.CommandScopedAgentHandler;
import com.openjiuwen.service.server.agent.ConfigRequestHandler;
import com.openjiuwen.service.server.agent.DotEnv;
import com.openjiuwen.service.server.agent.LifecycleInterruptHandler;
import com.openjiuwen.service.server.agent.ModelProfile;
import com.openjiuwen.service.server.agent.ProjectRequestHandler;
import com.openjiuwen.service.server.agent.RoutingAgentHandler;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.nio.file.Path;
import java.util.List;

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
     * Creates the process-wide handler the SDK orchestrator talks to.
     *
     * <p>Each request gets its own agent, built from the model the request resolved to in the workspace of
     * its session and stopped when the request ends. The command runtime the agent borrows is released with it.
     *
     * @param lifecycle process owner of the Runner, provided by {@link HarnessLifecycleConfiguration}
     * @param runtimes owner of the command runtimes
     * @param properties startup parameters, for the skills directory
     * @return the routing handler
     */
    @Bean
    @ConditionalOnMissingBean(AgentHandler.class)
    public RoutingAgentHandler routingAgentHandler(PooledCoreRunnerLifecycle lifecycle, CommandRuntimeRegistry runtimes,
            AgentServerProperties properties) {
        Path fallback = properties.resolveDataDirectory().resolve("workspace");
        String skillsDirectory = properties.resolveDataDirectory().resolve("skills").toString();
        return new RoutingAgentHandler((profile, request) -> {
            Path workspace = workspaceOf(request, fallback);
            HarnessOptions options = HarnessOptions.builder()
                    .commandRuntimeFactory(runtimes::acquire)
                    .addSkillDirectory(skillsDirectory)
                    // The permission engine asks before a restricted tool runs unless the session chose
                    // full access; the E2A handler writes the choice of the session into the request.
                    .permissionPolicy(!SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS
                            .equals(permissionProfileOf(request)))
                    .build();
            AgentHandler agent = HarnessAgentFactory.buildHandler(toDefinition(profile), workspace, options, lifecycle);
            return new CommandScopedAgentHandler(agent, runtimes, workspace);
        });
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
     * @return the request handler
     */
    @Bean
    @ConditionalOnMissingBean(E2ARequestHandler.class)
    public AgentServerHandler agentServerHandler(SessionStore store, YamlModelConfigReader models,
            RoutingAgentHandler routing, ServeOrchestrator orchestrator, CommandRuntimeRegistry runtimes,
            ProjectStore projects, AgentServerProperties properties, PooledCoreRunnerLifecycle lifecycle) {
        Path agentHome = properties.resolveDataDirectory();
        // A deleted session also drops its Core checkpoints, which Core keeps after a run ends.
        return new AgentServerHandler(store, models, routing, orchestrator, runtimes,
                agentHome.resolve("workspace"), agentHome, projects, new ConfigRequestHandler(models),
                lifecycle::releaseSession);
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
