/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.runtime.cron.CronJobMethodDispatcher;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionData;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionRegistry;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseCapabilityException;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseIdentityStore;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseRequestScope;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseSkillAuthorization;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;
import com.openjiuwen.service.adapters.agentcore.harness.event.HarnessChunkEventMapper;
import com.openjiuwen.service.adapters.agentcore.harness.event.HarnessContextWindowResolver;
import com.openjiuwen.service.adapters.agentcore.harness.event.HarnessTokenEstimator;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptContext;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.RuntimePromptContextRegistry;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.bridge.ChunkEventMapper;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.E2AServeBridge;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.heartbeat.HeartbeatJobMethodHandler;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.HistoryCursor;
import com.openjiuwen.service.server.session.HistoryCursorPage;
import com.openjiuwen.service.server.session.HistoryPage;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.ProjectMetadata;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionCreateRequest;
import com.openjiuwen.service.server.session.SessionCreateResult;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionPage;
import com.openjiuwen.service.server.session.SessionPaths;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.server.session.WorkMode;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Implements the RPCs of phase one on top of the session store, the model configuration and the harness agent:
 * the eight session and chat RPCs every handler implements, plus the two session permission profile RPCs.
 *
 * <p>Responsibilities follow the split of design section 3.3: the protocol layer parses and encodes frames
 * and checks the request format; this handler enforces the business rules (mode, ownership, paging), reads
 * and writes the session files, selects the model and runs the agent. Session mutual exclusion, the approval
 * gate and frame numbering are already done by the dispatcher and are not repeated here.
 *
 * <p>Each chat turn is started through the SDK orchestrator, which acquires the agent of the turn from the
 * {@link RoutingAgentHandler} and releases it when the turn ends. The model, the workspace and the permission
 * profile of the session are bound before the turn starts, so the agent is built from the model the request
 * resolved to and from the profile recorded for the session at that moment.
 *
 * @since 2026-12-18
 */
public final class AgentServerHandler implements E2ARequestHandler {
    /**
     * Metadata key that carries the request timeout, in seconds, of an enterprise model template to the
     * assembly of the agent. A request without the key runs on the agent's default request time.
     */
    public static final String MODEL_TIMEOUT_SECONDS_KEY = "model_timeout_seconds";

    /**
     * Metadata key that carries the tenant of a request to the assembly of its agent. The personal edition
     * writes no key.
     */
    public static final String TENANT_KEY_KEY = "tenant_key";

    /** Metadata key of a run whose workspace is deleted afterwards, so that its agent must not serve another turn. */
    static final String SINGLE_USE_KEY = "agent_single_use";

    static final String CODE_MODEL_NOT_CONFIGURED = "MODEL_NOT_CONFIGURED";
    private static final String CODE_INVALID_HISTORY_CURSOR = "INVALID_HISTORY_CURSOR";
    private static final String CODE_HISTORY_SNAPSHOT_CHANGED = "HISTORY_SNAPSHOT_CHANGED";
    private static final String MODE_AGENT = "agent";
    private static final Set<String> WORK_MODES = Set.of("work", "code");
    private static final int HISTORY_PAGE_SIZE = 50;
    private static final int HISTORY_WINDOW = 200;
    private static final Duration DELETED_SESSION_RETENTION = Duration.ofMinutes(5);
    private static final int MAX_DELETED_SESSION_TOMBSTONES = 1024;
    private static final String DEFAULT_CHANNEL = "web";
    private static final String DEFAULT_LANGUAGE = "zh-CN";
    private static final String PROFILE_AUTOMATIC = "automatic";
    private static final Set<String> PERMISSION_PROFILES = Set.of(
            SessionMetadata.PermissionSelection.PROFILE_DEFAULT, PROFILE_AUTOMATIC,
            SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS);
    private static final Logger log = LoggerFactory.getLogger(AgentServerHandler.class);

    private final YamlModelConfigReader models;
    private final RoutingAgentHandler routing;
    private final ServeOrchestrator orchestrator;
    private final Path workspaceRoot;
    private final Path agentHome;
    private final ConcurrentHashMap<String, PausedTurn> pausedTurns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> recentlyDeletedSessions = new ConcurrentHashMap<>();

    /**
     * The session storage the personal edition and the tests use: fixed paths, built once at construction
     * (design D9). The enterprise edition resolves per request instead, see {@link #storesOf(E2ARequestContext)}.
     */
    private final SessionStore personalStore;

    /** The project registry of the personal edition, consulted when a request names a project; null unwired. */
    private final ProjectStore personalProjects;

    /** Tenant keys whose processing flags this process has already reset; see section 5.15. */
    private final Set<String> resetTenants = ConcurrentHashMap.newKeySet();

    /** Handlers of the configuration and project RPCs this class delegates to; may be {@code null}. */
    private final ConfigRequestHandler configHandler;

    /**
     * Drops what the agent runtime keeps for a session outside the session files, called when a session is
     * deleted; {@code null} when the runtime has nothing to drop, so the deletion then only removes the files.
     */
    private final Consumer<String> sessionResourcesReleaser;

    /** The enterprise configuration source; {@code EMPTY} for the personal edition and unwired tests. */
    private final EnterpriseAgentOptions enterpriseOptions;
    private final EnterpriseWorkspace workspace;
    private final AgentPool agentPool;

    /** Handler of the thirteen permission configuration RPCs; {@code null} leaves them at {@code METHOD_NOT_FOUND}. */
    private final PermissionRequestHandler permissionHandler;

    /** Skills and MCP servers; {@code null} leaves them out of the turns and their RPCs unanswered. */
    private final AgentServerExtensions extensions;

    /** Optional scheduled-task dispatchers wired by the instance; may be {@code null}. */
    private final CronJobMethodDispatcher cronDispatcher;
    private final HeartbeatJobMethodHandler heartbeatHandler;

    /** Handler of the A4P User Authorizer RPCs; {@code null} leaves A4P out. */
    private final A4PRequestHandler a4pHandler;

    /**
     * Creates the handler.
     *
     * @param store session storage
     * @param models model configuration reader
     * @param routing process-wide handler the orchestrator talks to; it builds the agent of each request from
     *                the model this handler binds before the request is handed over
     * @param orchestrator the SDK orchestrator that drives every chat turn
     * @param workspaceRoot directory the agent works in when the session names no project
     * @param agentHome directory holding configuration and skills
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, null);
    }

    /**
     * Creates the handler with the project registry a {@code session.create} consults to bind a session to
     * its project (design section 5.13). The registry is absent in tests that do not exercise projects.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry shared with the Python kernel, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                new ConfigRequestHandler(models));
    }

    /**
     * Creates the handler that answers every phase-one RPC. The configuration RPCs are delegated to the
     * configuration handler (design section 3.3); {@code null} leaves them at the interface defaults, which
     * answer {@code METHOD_NOT_FOUND}. The stores travel with the request: a request carrying an identity
     * triple resolves to the tenant's directories, every other request uses the given fixed stores.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the five configuration RPCs, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, null, EnterpriseAgentOptions.EMPTY, null);
    }

    /**
     * Creates the handler that answers every phase-one RPC, drops the runtime state of a deleted session and
     * takes the enterprise configuration source a resolved enterprise edition supplies. All other parameters
     * are those of the nine-argument constructor.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the five configuration RPCs, may be {@code null}
     * @param sessionResourcesReleaser called with the session identifier when a session is deleted, to drop what the
     *                                 agent runtime keeps outside the session files (the checkpoints of the session);
     *                                 {@code null} when the runtime has nothing to drop
     * @param enterpriseOptions the enterprise configuration source, {@code EMPTY} for the personal edition
     * @param workspace the workspace interface the {@code workspace.*} methods run on, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, sessionResourcesReleaser, enterpriseOptions, workspace,
                null, null, null, null, null);
    }

    /**
     * Creates the handler with the enterprise configuration source and the pool that lends the agents. All
     * other parameters are those of the twelve-argument constructor that takes a
     * {@code sessionResourcesReleaser}.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the five configuration RPCs, may be {@code null}
     * @param sessionResourcesReleaser called with the session identifier when a session is deleted; {@code null}
     *                                when the runtime has nothing to drop
     * @param enterpriseOptions the enterprise configuration source, {@code EMPTY} for the personal edition
     * @param workspace the workspace interface, may be {@code null} for the personal edition
     * @param agentPool the pool that lends agents, which clears what a deleted session left in them;
     *                  {@code null} when the runtime keeps no agents
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace, AgentPool agentPool) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, sessionResourcesReleaser, enterpriseOptions, workspace, null, null, agentPool);
    }

    /**
     * Creates the handler that answers the thirteen permission configuration RPCs and the skill and MCP RPCs,
     * and equips every turn with the skills and MCP servers of its user. All other parameters are those of the
     * twelve-argument constructor.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the five configuration RPCs, may be {@code null}
     * @param sessionResourcesReleaser called with the session identifier when a session is deleted, to drop what the
     *                                 agent runtime keeps outside the session files; {@code null} when the runtime has
     *                                 nothing to drop
     * @param enterpriseOptions the enterprise configuration source, {@code EMPTY} for the personal edition
     * @param workspace the workspace interface the {@code workspace.*} methods run on, may be {@code null}
     * @param permissionHandler handler of the permission configuration RPCs, may be {@code null}; {@code null} leaves
     *                          them at the interface defaults, which answer {@code METHOD_NOT_FOUND}
     * @param extensions skills and MCP servers, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace, PermissionRequestHandler permissionHandler,
            AgentServerExtensions extensions) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, sessionResourcesReleaser, enterpriseOptions, workspace, permissionHandler,
                extensions, null);
    }

    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace, PermissionRequestHandler permissionHandler,
            AgentServerExtensions extensions, AgentPool agentPool) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, sessionResourcesReleaser, enterpriseOptions, workspace, permissionHandler,
                extensions, agentPool, null, null);
    }

    /**
     * Creates the handler with every optional part: the enterprise configuration source, the pool that lends
     * the agents, and the handlers of the permission configuration, skill and MCP RPCs. All other
     * parameters are those of the twelve-argument constructor that takes a {@code sessionResourcesReleaser}.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the five configuration RPCs, may be {@code null}
     * @param sessionResourcesReleaser called with the session identifier when a session is deleted; {@code null}
     *                                when the runtime has nothing to drop
     * @param enterpriseOptions the enterprise configuration source, {@code EMPTY} for the personal edition
     * @param workspace the workspace interface, may be {@code null} for the personal edition
     * @param permissionHandler handler of the permission configuration RPCs, may be {@code null}
     * @param extensions skills and MCP servers, may be {@code null}
     * @param agentPool the pool that lends agents, which clears what a deleted session left in them;
     *                  {@code null} when the runtime keeps no agents
     * @param cronDispatcher dispatcher of {@code cron.job.*}, may be {@code null}
     * @param heartbeatHandler handler of {@code heartbeat.*}, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace, PermissionRequestHandler permissionHandler,
            AgentServerExtensions extensions, AgentPool agentPool,
            CronJobMethodDispatcher cronDispatcher, HeartbeatJobMethodHandler heartbeatHandler) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, sessionResourcesReleaser, enterpriseOptions, workspace, permissionHandler,
                extensions, agentPool, cronDispatcher, heartbeatHandler, null);
    }

    /**
     * Creates the handler with every optional part plus the A4P User Authorizer RPC handler.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the configuration RPCs, may be {@code null}
     * @param sessionResourcesReleaser called with the session identifier when a session is deleted; {@code null}
     *                                when the runtime has nothing to drop
     * @param enterpriseOptions the enterprise configuration source, {@code EMPTY} for the personal edition
     * @param workspace the workspace interface, may be {@code null} for the personal edition
     * @param permissionHandler handler of the permission configuration RPCs, may be {@code null}
     * @param extensions skills and MCP servers, may be {@code null}
     * @param agentPool the pool that lends agents, which clears what a deleted session left in them;
     *                  {@code null} when the runtime keeps no agents
     * @param cronDispatcher dispatcher of {@code cron.job.*}, may be {@code null}
     * @param heartbeatHandler handler of {@code heartbeat.*}, may be {@code null}
     * @param a4pHandler handler of the A4P RPCs, may be {@code null}
     * @since 2026-12-30
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace, PermissionRequestHandler permissionHandler,
            AgentServerExtensions extensions, AgentPool agentPool,
            CronJobMethodDispatcher cronDispatcher, HeartbeatJobMethodHandler heartbeatHandler,
            A4PRequestHandler a4pHandler) {
        this.personalStore = store;
        this.models = models;
        this.routing = routing;
        this.orchestrator = orchestrator;
        this.personalProjects = projects;
        this.configHandler = configHandler;
        this.sessionResourcesReleaser = sessionResourcesReleaser;
        this.enterpriseOptions = Objects.requireNonNullElse(enterpriseOptions, EnterpriseAgentOptions.EMPTY);
        this.workspace = workspace;
        this.permissionHandler = permissionHandler;
        this.extensions = extensions;
        this.agentPool = agentPool;
        this.cronDispatcher = cronDispatcher;
        this.heartbeatHandler = heartbeatHandler;
        this.a4pHandler = a4pHandler;
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.agentHome = agentHome.toAbsolutePath().normalize();
    }

    /**
     * Creates the handler that also answers the scheduled-task RPCs.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the configuration RPCs, may be {@code null}
     * @param cronDispatcher dispatcher of {@code cron.job.*}, may be {@code null}
     * @param heartbeatHandler handler of {@code heartbeat.*}, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            CronJobMethodDispatcher cronDispatcher, HeartbeatJobMethodHandler heartbeatHandler) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, null, EnterpriseAgentOptions.EMPTY, null, null, null, null,
                cronDispatcher, heartbeatHandler);
    }

    /**
     * Creates the handler that answers the skill/MCP and scheduled-task RPCs without a permission handler.
     *
     * @param store session storage of the personal edition
     * @param models the reader of config.yaml
     * @param routing the process-wide handler that cancels or clears a conversation
     * @param orchestrator the orchestrator that runs the turns
     * @param workspaceRoot the root directory of the workspace
     * @param agentHome the home directory of the agent
     * @param projects project registry of the personal edition, may be {@code null}
     * @param configHandler handler of the configuration RPCs, may be {@code null}
     * @param sessionResourcesReleaser called with the session identifier when a session is deleted; {@code null}
     *                                 when the runtime has nothing to drop
     * @param enterpriseOptions the enterprise configuration source, {@code EMPTY} for the personal edition
     * @param workspace the workspace interface the {@code workspace.*} methods run on, may be {@code null}
     * @param extensions skills and MCP servers, may be {@code null}
     * @param cronDispatcher dispatcher of {@code cron.job.*}, may be {@code null}
     * @param heartbeatHandler handler of {@code heartbeat.*}, may be {@code null}
     */
    public AgentServerHandler(SessionStore store, YamlModelConfigReader models, RoutingAgentHandler routing,
            ServeOrchestrator orchestrator, Path workspaceRoot,
            Path agentHome, ProjectStore projects, ConfigRequestHandler configHandler,
            Consumer<String> sessionResourcesReleaser, EnterpriseAgentOptions enterpriseOptions,
            EnterpriseWorkspace workspace, AgentServerExtensions extensions,
            CronJobMethodDispatcher cronDispatcher, HeartbeatJobMethodHandler heartbeatHandler) {
        this(store, models, routing, orchestrator, workspaceRoot, agentHome, projects,
                configHandler, sessionResourcesReleaser, enterpriseOptions, workspace, null,
                extensions, null, cronDispatcher, heartbeatHandler);
    }

    /**
     * Returns the process-wide handler, for the assembly to cancel or clear a conversation from outside a chat.
     *
     * @return the process-wide handler, for the assembly to cancel or clear a conversation from outside a chat
     */
    public RoutingAgentHandler routing() {
        return routing;
    }

    /**
     * Resolves the storage of one request from its identity (design D11, section 5.15). A request that
     * carries an identity triple resolves to the tenant's directories on the shared volume; the first request
     * of a tenant in this process also resets the tenant's processing flags, the enterprise form of
     * requirement R6. Every other request uses the fixed personal stores built at construction, whose paths
     * and reset timing stay as they were before the tenant resolution existed.
     *
     * <p>The stores are built fresh and used for exactly this request; nothing caches a directory handle
     * across requests (invariant I16).
     *
     * @param request the request about to be processed
     * @return the storage the request reads and writes
     */
    private RequestStores storesOf(E2ARequestContext request) {
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        if (identity == null) {
            return new RequestStores(personalStore, personalProjects, agentHome);
        }
        String tenantKey = TenantKey.of(identity.groupId(), identity.botId(), identity.userId());
        SessionPaths paths = SessionPaths.enterprise(agentHome, tenantKey);
        FileSessionStore sessions = new FileSessionStore(paths.sessionsRoot());
        if (resetTenants.add(tenantKey)) {
            List<String> stuck = sessions.resetProcessing();
            if (!stuck.isEmpty()) {
                log.warn("Could not clear the processing flag of {} session(s) of tenant {}: {}",
                        stuck.size(), tenantKey, stuck);
            }
        }
        // The agent root of the tenant is the directory the session paths share; the default projects anchor
        // at its workspace subdirectory (section 5.12), so the registry resolves inside the tenant too.
        Path tenantAgentRoot = paths.projectsFile().getParent();
        FileProjectStore projects = new FileProjectStore(paths.projectsFile(),
                tenantAgentRoot.resolve("workspace"));
        // Every request of the tenant records the Agent identity it names, as the Python request binding does;
        // a chat request used to be the only path that wrote it.
        EnterpriseIdentityStore.persist(tenantAgentRoot, request.metadata().get("agent_identity"));
        return new RequestStores(sessions, projects, tenantAgentRoot);
    }

    @Override
    public HandlerResult createSession(E2ARequestContext request) {
        String mode = normalizedMode(text(request.params().get("mode"), MODE_AGENT));
        String rawWorkMode = text(request.params().get("work_mode"), "");
        String requestedProjectId = text(request.params().get("project_id"), "");
        String workMode = rawWorkMode.isBlank()
                ? defaultWorkModeForProject(request, requestedProjectId) : rawWorkMode;
        if (!MODE_AGENT.equals(mode) || !WORK_MODES.contains(workMode)) {
            return HandlerResult.fail(E2AConstants.CODE_MODE_NOT_IMPLEMENTED,
                    "Only agent sessions with work or code mode are supported");
        }
        String createToken = text(request.params().get("create_token"), "");
        if (createToken.isBlank()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "create_token is required");
        }
        String requestedModel = text(request.params().get("model_name"), "");
        String resolvedModel;
        // Resolve enterprise requests from the bound model templates first, as selectModel does for chat.
        // An HTTP session.create request may name a model that exists only in model_template, not in the
        // personal edition's config.yaml. Checking config.yaml first would reject it as MODEL_NOT_CONFIGURED.
        // Fall back to config.yaml when no template matches, preserving the personal edition behavior.
        E2ARequestContext.TenantIdentity createIdentity = request.tenantIdentity();
        if (createIdentity != null) {
            Optional<EnterpriseAgentOptions.EnterpriseModel> enterpriseModel =
                    enterpriseOptionsOf(request).resolveModel(createIdentity.botId(), requestedModel);
            if (enterpriseModel.isPresent()) {
                resolvedModel = enterpriseModel.get().definition().modelName();
                return createResolvedSession(request, createToken, mode, workMode, resolvedModel);
            }
        }
        try {
            if (requestedModel.isBlank()) {
                resolvedModel = models.active().map(ModelProfile::modelName).orElse("");
            } else {
                Optional<ModelProfile> profile = models.resolve(requestedModel);
                if (profile.isEmpty()) {
                    return HandlerResult.fail(CODE_MODEL_NOT_CONFIGURED,
                            "Requested model is not configured: " + requestedModel);
                }
                resolvedModel = profile.get().modelName();
            }
        } catch (ModelConfigException error) {
            return HandlerResult.fail(E2AConstants.CODE_AGENT_EXECUTION_ERROR, error.getMessage());
        }
        return createResolvedSession(request, createToken, mode, workMode, resolvedModel);
    }

    /**
     * Session-level work mode derivation used when {@code work_mode} is omitted: the default code project
     * implies code work, and a stored project contributes its own work mode; everything else stays work.
     *
     * @param request the request that creates the session
     * @param projectId the requested project identifier, empty when absent
     * @return the derived work mode
     */
    private String defaultWorkModeForProject(E2ARequestContext request, String projectId) {
        if (WorkMode.DEFAULT_PROJECT_ID_CODE.equals(projectId)) {
            return "code";
        }
        if (projectId.isEmpty() || WorkMode.DEFAULT_PROJECT_ID_WORK.equals(projectId)) {
            return "work";
        }
        try {
            ProjectStore registry = storesOf(request).projects();
            if (registry != null) {
                Optional<ProjectMetadata> stored = registry.get(projectId);
                if (stored.isPresent() && !stored.get().workMode().isBlank()) {
                    return stored.get().workMode();
                }
            }
        } catch (com.openjiuwen.service.server.session.ProjectStoreException | IllegalStateException
                | IllegalArgumentException ignored) {
            // An invalid or missing project is rejected by the binding step with its own code.
        }
        return "work";
    }

    /**
     * Writes the session once the model has been resolved from either the enterprise templates or config.yaml.
     *
     * @param request the request that creates the session
     * @param createToken the token that makes the creation idempotent
     * @param mode the mode of the session
     * @param workMode the work mode of the session
     * @param resolvedModel the model that was resolved for the session
     * @return the answer of {@code session.create}
     */
    private HandlerResult createResolvedSession(E2ARequestContext request, String createToken, String mode,
            String workMode, String resolvedModel) {
        SessionCreateRequest createRequest;
        RequestStores stores = storesOf(request);
        try {
            String cronId = text(request.params().get("cron_id"), "");
            createRequest = new SessionCreateRequest(createToken, request.channel(), requester(request),
                    text(request.params().get("title"), ""), mode, workMode, resolvedModel,
                    text(request.params().get("project_id"), ""),
                    text(request.params().get("project_dir"), ""), cronId);
            // The binding rules of design section 5.13 run before the session is written: they decide which
            // project the session belongs to and whether the request may proceed at all.
            ProjectBinding binding = bindProject(createRequest, stores.projects());
            createRequest = new SessionCreateRequest(createRequest.createToken(), createRequest.channelId(),
                    createRequest.userId(), createRequest.title(), createRequest.mode(), createRequest.workMode(),
                    createRequest.model(), binding.projectId(), binding.projectDir(), cronId);
        } catch (IllegalArgumentException invalid) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, invalid.getMessage());
        } catch (BindFailure refused) {
            return HandlerResult.fail(refused.code, refused.getMessage());
        }
        SessionCreateResult result;
        try {
            result = stores.sessions().create(createRequest);
        } catch (IllegalArgumentException invalid) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, invalid.getMessage());
        }
        Map<String, Object> payload = new LinkedHashMap<>(result.metadata().toMap());
        // Python session.create exposes both snake_case metadata and camelCase summary keys.
        payload.put("sessionId", result.metadata().sessionId());
        payload.put("projectId", result.metadata().projectId());
        payload.put("projectDir", result.metadata().projectDir());
        payload.put("workMode", result.metadata().workMode());
        payload.put("created", result.isCreated());
        return HandlerResult.ok(payload);
    }

    /**
     * Resolves the project binding of a new session (design section 5.13). A request that names no project
     * is bound to the virtual default project of its work mode; a request that names a real project must
     * name one that exists and is visible, and a {@code project_dir} that contradicts the record is refused.
     * <p>Failures travel as {@link BindFailure}, so the caller answers the code the design fixes per case:
     * {@code NOT_FOUND} for a project that is absent or removed, {@code BAD_REQUEST} for contradictory or
     * malformed parameters.
     *
     * @param createRequest the parsed {@code session.create} request
     * @param projects the project registry the binding is resolved against
     * @return the binding of the session, or a {@code BindFailure} travels out of the method when it is refused
     */
    private ProjectBinding bindProject(SessionCreateRequest createRequest, ProjectStore projects) {
        String requestedId = createRequest.projectId();
        String requestedDir = createRequest.projectDir();
        if (WorkMode.isDefaultProjectId(requestedId)) {
            if (!requestedDir.isEmpty()) {
                throw new BindFailure(E2AConstants.CODE_BAD_REQUEST,
                        "project_dir is not allowed for a default project");
            }
            // An explicit default identifier must agree with the work mode of the session.
            if (!requestedId.isEmpty() && !WorkMode.resolveDefaultProjectId(createRequest.workMode())
                    .equals(requestedId)) {
                throw new BindFailure(E2AConstants.CODE_BAD_REQUEST, "work_mode " + createRequest.workMode()
                        + " does not match project_id " + requestedId);
            }
            return new ProjectBinding(WorkMode.resolveDefaultProjectId(createRequest.workMode()), "");
        }
        if (projects == null) {
            throw new BindFailure(E2AConstants.CODE_BAD_REQUEST,
                    "project_id requires a project registry, which is not configured");
        }
        // The store validates the identifier's shape and throws its coded failure for a malformed one; the
        // caller turns that failure into the same code the store would have answered.
        com.openjiuwen.service.server.session.ProjectMetadata project;
        try {
            project = projects.get(requestedId).orElse(null);
        } catch (com.openjiuwen.service.server.session.ProjectStoreException malformed) {
            throw new BindFailure(malformed.code(), malformed.getMessage());
        }
        if (project == null || project.isHidden()) {
            // NOT_FOUND: the design fixes this code so the WebUI can tell a removed project from a bad one.
            throw new BindFailure(E2AConstants.CODE_NOT_FOUND,
                    "Project not found: " + requestedId);
        }
        if (!requestedDir.isEmpty()) {
            String normalized = Path.of(requestedDir).toAbsolutePath().normalize().toString();
            if (!project.projectDir().equals(normalized)) {
                throw new BindFailure(E2AConstants.CODE_BAD_REQUEST, "project_dir does not match the project"
                        + " record: " + requestedId);
            }
        }
        return new ProjectBinding(project.projectId(), project.projectDir());
    }

    /** A binding refusal that carries the code the design fixes for its case. */
    private static final class BindFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;

        BindFailure(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** The project a new session is bound to. */
    private record ProjectBinding(String projectId, String projectDir) {
    }

    @Override
    public HandlerResult listSessions(E2ARequestContext request) {
        int limit = integer(request.params().get("limit"), 20);
        int offset = integer(request.params().get("offset"), 0);
        SessionPage page = storesOf(request).sessions().list(limit, offset);
        List<Map<String, Object>> sessions = new ArrayList<>();
        for (SessionMetadata metadata : page.sessions()) {
            if (ownedBy(metadata, requester(request))) {
                sessions.add(metadata.toMap());
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessions", sessions);
        payload.put("total", page.total());
        payload.put("limit", page.limit());
        payload.put("offset", page.offset());
        return HandlerResult.ok(payload);
    }

    @Override
    public HandlerResult getSession(E2ARequestContext request) {
        return authorizedSession(request).map(metadata -> HandlerResult.ok(metadata.toMap()))
                .orElseGet(() -> HandlerResult.fail(E2AConstants.CODE_SESSION_NOT_FOUND,
                        "Session not found: " + request.sessionId()));
    }

    @Override
    public HandlerResult renameSession(E2ARequestContext request) {
        return authorizedSession(request).flatMap(metadata -> storesOf(request).sessions().rename(
                metadata.sessionId(), text(request.params().get("title"), ""))).map(renamed -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("session_id", renamed.sessionId());
            payload.put("title", renamed.title());
            return HandlerResult.ok(payload);
        }).orElseGet(() -> HandlerResult.fail(E2AConstants.CODE_SESSION_NOT_FOUND,
                "Session not found: " + request.sessionId()));
    }

    /**
     * Lets the process forget a session that was deleted: what the session is running stops first, the agent and
     * the foreground commands it started, then every agent that served it drops what the session left behind.
     *
     * @param sessionId the session
     */
    private void releaseSessionRuntime(String sessionId) {
        try {
            stopAgent(sessionId);
            routing.clearSession(sessionId);
            if (agentPool != null) {
                agentPool.cleanupSessionRuntime(sessionId);
            }
        } catch (RuntimeException error) {
            log.warn("Session runtime of {} was not fully released: {}", sessionId, error.toString());
        }
    }

    /**
     * Resolves the directory that holds the sessions of the tenant of the request.
     *
     * @param request the request whose tenant sessions directory is resolved
     * @return the directory of the tenant's sessions
     */
    private Path sessionsRootOf(E2ARequestContext request) {
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        if (identity == null) {
            return SessionPaths.personal(agentHome).sessionsRoot();
        }
        return SessionPaths.enterprise(agentHome,
                TenantKey.of(identity.groupId(), identity.botId(), identity.userId())).sessionsRoot();
    }

    @Override
    public HandlerResult pinSession(E2ARequestContext request) {
        Optional<SessionMetadata> current = authorizedSession(request);
        if (current.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_SESSION_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        Object rawPinned = request.params().get("pinned");
        if (!(rawPinned instanceof Boolean isPinned)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "pinned must be boolean");
        }
        SessionMetadata target = current.get();
        if (isPinned && !"web".equals(target.channelId())
                && (target.cronId() == null || target.cronId().isBlank())) {
            return HandlerResult.fail(E2AConstants.CODE_FORBIDDEN,
                    "cron execution session without cron_id cannot be pinned");
        }
        SessionStore sessions = storesOf(request).sessions();
        List<SessionMetadata> pinnedSessions = new ArrayList<>();
        for (SessionMetadata candidate : sessions.list(200, 0).sessions()) {
            if (candidate.isPinned() && !candidate.sessionId().equals(target.sessionId())) {
                pinnedSessions.add(candidate);
            }
        }
        pinnedSessions.sort(Comparator.comparingInt(SessionMetadata::pinOrder)
                .thenComparing(SessionMetadata::sessionId));
        int newOrder = 0;
        if (isPinned) {
            List<SessionMetadata> ordered = new ArrayList<>(pinnedSessions);
            ordered.add(0, target);
            for (int i = 0; i < ordered.size(); i++) {
                SessionMetadata candidate = ordered.get(i);
                if (candidate.sessionId().equals(target.sessionId())) {
                    newOrder = i + 1;
                } else {
                    sessions.updatePin(candidate.sessionId(), true, i + 1);
                }
            }
            sessions.updatePin(target.sessionId(), true, newOrder);
        } else {
            sessions.updatePin(target.sessionId(), false, 0);
            for (int i = 0; i < pinnedSessions.size(); i++) {
                sessions.updatePin(pinnedSessions.get(i).sessionId(), true, i + 1);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", target.sessionId());
        payload.put("pinned", isPinned);
        payload.put("pin_order", newOrder);
        return HandlerResult.ok(payload);
    }

    @Override
    public HandlerResult deleteSession(E2ARequestContext request) {
        Optional<SessionMetadata> authorized = authorizedSession(request);
        if (authorized.isEmpty()) {
            if (sessionById(request).isPresent()) {
                return HandlerResult.fail(E2AConstants.CODE_SESSION_NOT_FOUND,
                        "Session not found: " + request.sessionId());
            }
            if (isRecentlyDeleted(request.sessionId())) {
                // Python accepts a repeated delete while the session's cleanup is still finalizing. The Java
                // implementation removes the files synchronously, so a recent tombstone keeps the same
                // idempotent receipt for callers that delete a cron execution session after its job.
                return HandlerResult.ok(deletedSessionReceipt(request.sessionId()));
            }
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        SessionMetadata metadata = authorized.get();
        // Only asks the runtime to drop its state for the session. The outcome does not decide the
        // deletion: the session is its files, and the checkpoints kept for it expire on their own, so a
        // checkpointer that is slow or down must not keep a session from being deleted.
        releaseSessionResources(metadata.sessionId());
        storesOf(request).sessions().delete(metadata.sessionId());
        rememberDeletedSession(metadata.sessionId());
        pausedTurns.remove(metadata.sessionId());
        releaseSessionRuntime(metadata.sessionId());
        // The session goes for good: its skill approvals are tombstoned, so a late answer cannot revive them.
        EnterpriseSkillAuthorization.clearDeleted(metadata.sessionId(), sessionsRootOf(request), agentHome);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", metadata.sessionId());
        return HandlerResult.ok(payload);
    }

    /**
     * Reads a session without applying the ownership rule, to tell a missing session from another user's.
     *
     * @param request the request naming the session
     * @return the stored session, or empty when absent or the identifier is malformed
     */
    private Optional<SessionMetadata> sessionById(E2ARequestContext request) {
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        try {
            return storesOf(request).sessions().get(sessionId);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /**
     * Records a session whose files this handler has just removed, so a repeated cleanup delete is idempotent.
     *
     * @param sessionId identifier of the deleted session
     */
    private void rememberDeletedSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        if (recentlyDeletedSessions.size() >= MAX_DELETED_SESSION_TOMBSTONES) {
            Instant cutoff = now.minus(DELETED_SESSION_RETENTION);
            recentlyDeletedSessions.entrySet().removeIf(entry -> entry.getValue().isBefore(cutoff));
        }
        if (recentlyDeletedSessions.size() < MAX_DELETED_SESSION_TOMBSTONES) {
            recentlyDeletedSessions.put(sessionId, now);
        }
    }

    /**
     * Tells whether this handler recently deleted the session.
     *
     * @param sessionId identifier of the session
     * @return true while the tombstone is fresh
     */
    private boolean isRecentlyDeleted(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        Instant deletedAt = recentlyDeletedSessions.get(sessionId);
        if (deletedAt == null) {
            return false;
        }
        if (deletedAt.plus(DELETED_SESSION_RETENTION).isBefore(Instant.now())) {
            recentlyDeletedSessions.remove(sessionId, deletedAt);
            return false;
        }
        return true;
    }

    /**
     * Builds the accepted-delete receipt Python returns while a session's delete is finalizing.
     *
     * @param sessionId identifier of the deleted session
     * @return the receipt payload
     */
    private static Map<String, Object> deletedSessionReceipt(String sessionId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", sessionId);
        payload.put("accepted", true);
        payload.put("finalizing", false);
        payload.put("stop_pending", false);
        payload.put("project_id", "");
        return payload;
    }

    /**
     * Asks the agent runtime to drop what it keeps for the session outside its files.
     *
     * @param sessionId identifier of the session about to be deleted
     */
    private void releaseSessionResources(String sessionId) {
        if (sessionResourcesReleaser == null) {
            return;
        }
        try {
            sessionResourcesReleaser.accept(sessionId);
        } catch (RuntimeException failure) {
            log.warn("The runtime state of session {} may outlive the deleted session", sessionId, failure);
        }
    }

    /**
     * Ownership rule of design section 1.6, fact 14: an empty side always passes.
     *
     * @param request the request whose session is looked up
     * @return the session the request may use, or empty when the ownership rule does not pass
     */
    private Optional<SessionMetadata> authorizedSession(E2ARequestContext request) {
        return authorizedSession(request, storesOf(request).sessions());
    }

    private static Optional<SessionMetadata> authorizedSession(E2ARequestContext request, SessionStore sessions) {
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        try {
            Optional<SessionMetadata> metadata = sessions.get(sessionId);
            return metadata.filter(value -> ownedBy(value, requester(request)));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static boolean ownedBy(SessionMetadata metadata, String requester) {
        String owner = metadata.userId() == null ? "" : metadata.userId();
        return owner.isEmpty() || requester.isEmpty() || owner.equals(requester);
    }

    private static String requester(E2ARequestContext request) {
        String userId = request.userId();
        return E2ARequestContext.ANONYMOUS_USER.equals(userId) ? "" : text(userId, "");
    }

    @Override
    public void history(E2ARequestContext request, ResponseChannel channel) {
        Optional<SessionMetadata> session = authorizedSession(request);
        if (session.isEmpty()) {
            sendErrorAndClose(channel, request, E2AConstants.CODE_SESSION_NOT_FOUND,
                    "Session not found: " + request.sessionId());
            return;
        }
        String sessionId = session.get().sessionId();
        // The WebUI always asks with a cursor key, even for the first batch. Python picks the protocol the
        // same way: a cursor key, or a limit without a page number, means the cursor protocol.
        boolean isCursorProtocol = request.params().containsKey("cursor")
                || (request.params().containsKey("limit") && !request.params().containsKey("page_idx"));
        if (isCursorProtocol) {
            historyByCursor(request, channel, sessionId);
            return;
        }
        int pageIndex = integer(request.params().get("page_idx"), 1);
        int pageSize = integer(request.params().get("limit"), HISTORY_PAGE_SIZE);
        try {
            HistoryPage page = storesOf(request).sessions().historyPage(sessionId, pageIndex, pageSize);
            // The dispatcher numbers every frame of the stream, starting at 0; the number written here is
            // replaced on the way out, so one constant serves.
            for (HistoryRecord record : page.records()) {
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("event_type", E2AResponse.EVENT_HISTORY_MESSAGE);
                event.put("message", record.toMap());
                event.put("session_id", sessionId);
                event.put("page_idx", page.pageIndex());
                event.put("total_pages", page.totalPages());
                channel.send(E2AResponse.chunk(request.requestId(), event, request.channel(), 0));
            }
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("event_type", E2AResponse.EVENT_HISTORY_MESSAGE);
            done.put("status", "done");
            done.put("session_id", sessionId);
            done.put("page_idx", page.pageIndex());
            done.put("total_pages", page.totalPages());
            channel.send(E2AResponse.complete(request.requestId(), done, request.channel(), request.isStream(), 0));
        } catch (IllegalArgumentException invalid) {
            sendErrorAndClose(channel, request, E2AConstants.CODE_BAD_REQUEST, invalid.getMessage());
            return;
        }
        channel.close();
    }

    /**
     * Streams one batch of the cursor protocol the WebUI restores a session with: one {@code history.message}
     * frame per record with the record under {@code message}, and a closing frame that carries the cursor
     * metadata. The WebUI treats a closing frame without that metadata as an invalid response and retries,
     * so the four cursor fields are present on every frame, as they are in Python.
     *
     * @param request the request
     * @param channel the response channel
     * @param sessionId the authorized session
     */
    private void historyByCursor(E2ARequestContext request, ResponseChannel channel, String sessionId) {
        SessionStore store = storesOf(request).sessions();
        String cursor = text(request.params().get("cursor"), null);
        int limit = integer(request.params().get("limit"), HISTORY_PAGE_SIZE);
        HistoryCursorPage page;
        try {
            page = store.historyCursorPage(sessionId, cursor, limit);
        } catch (HistoryCursor.InvalidHistoryCursorException invalid) {
            sendHistoryErrorAndClose(channel, request, sessionId, cursor, CODE_INVALID_HISTORY_CURSOR,
                    invalid.getMessage());
            return;
        } catch (HistoryCursorPage.SnapshotChangedException changed) {
            sendHistoryErrorAndClose(channel, request, sessionId, cursor, CODE_HISTORY_SNAPSHOT_CHANGED,
                    changed.getMessage());
            return;
        }
        // The dispatcher numbers every frame of the stream, starting at 0; the number written here is
        // replaced on the way out, so one constant serves.
        for (HistoryRecord record : page.records()) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", E2AResponse.EVENT_HISTORY_MESSAGE);
            event.put("message", record.toMap());
            event.putAll(cursorMeta(sessionId, cursor, page));
            channel.send(E2AResponse.chunk(request.requestId(), event, request.channel(), 0));
        }
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("event_type", E2AResponse.EVENT_HISTORY_MESSAGE);
        done.put("status", "done");
        done.putAll(cursorMeta(sessionId, cursor, page));
        channel.send(E2AResponse.complete(request.requestId(), done, request.channel(), request.isStream(), 0));
        channel.close();
    }

    /**
     * Builds the cursor metadata every frame of a batch carries. {@code has_more} and {@code next_cursor}
     * are bound together the way the WebUI validates them: a {@code next_cursor} only with more records,
     * {@code null} otherwise.
     *
     * @param sessionId the session
     * @param cursor the cursor this batch was requested with
     * @param page the batch
     * @return the metadata, in wire order
     */
    private static Map<String, Object> cursorMeta(String sessionId, String cursor, HistoryCursorPage page) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("session_id", sessionId);
        meta.put("subagent_id", "");
        meta.put("cursor", cursor);
        meta.put("next_cursor", page.nextCursor());
        meta.put("has_more", page.hasMore());
        meta.put("snapshot_id", page.snapshotId());
        meta.put("snapshot_end", page.snapshotEnd());
        return meta;
    }

    /**
     * Ends a history stream with a {@code history.message} frame in error state, the form the WebUI handles
     * for a cursor it cannot use; it then restarts the restore or reports the failure.
     *
     * @param channel the response channel
     * @param request the request
     * @param sessionId the session
     * @param cursor the cursor that failed
     * @param code error code
     * @param message what is wrong with the cursor
     */
    private static void sendHistoryErrorAndClose(ResponseChannel channel, E2ARequestContext request,
            String sessionId, String cursor, String code, String message) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", E2AResponse.EVENT_HISTORY_MESSAGE);
        event.put("status", "error");
        event.put("error", message);
        event.put("code", code);
        event.put("session_id", sessionId);
        event.put("subagent_id", "");
        event.put("cursor", cursor);
        channel.send(E2AResponse.complete(request.requestId(), event, request.channel(), request.isStream(), 0));
        channel.close();
    }

    @Override
    public HandlerResult interrupt(E2ARequestContext request) {
        String intent = interruptIntent(request.params().get("intent"));
        Optional<SessionMetadata> session = authorizedSession(request);
        if (session.isEmpty()) {
            if (sessionById(request).isPresent()) {
                return HandlerResult.fail(E2AConstants.CODE_SESSION_NOT_FOUND,
                        "Session not found: " + request.sessionId());
            }
            // Python cancel_request answers an already ended or absent session with success instead of an
            // error: there is no live execution left to stop, and the caller treats that as an idle stop.
            return HandlerResult.ok(interruptAlreadyIdlePayload(request.sessionId(), intent));
        }
        String sessionId = session.get().sessionId();
        // The dispatcher has already cancelled the stream and owns the pending-approval rollback. What is
        // left for this handler is to make the execution itself stop: interrupt the thread that runs the
        // model loop.
        boolean isCancelled = stopAgent(sessionId);
        pausedTurns.remove(sessionId);
        if (!"supplement".equals(intent)) {
            // A cancelled task releases the temporary permissions its skills were granted.
            EnterpriseSkillAuthorization.revoke(sessionId, "task_cancelled", sessionsRootOf(request), agentHome);
        }
        return HandlerResult.ok(interruptPayload(sessionId, intent, isCancelled));
    }

    /**
     * Builds the Python-compatible {@code already_idle} answer for a session that has no live execution.
     *
     * @param sessionId the session named by the request
     * @param intent the intent of the interrupt, {@code cancel} or {@code supplement}
     * @return the payload of the interrupt answer
     */
    private static Map<String, Object> interruptAlreadyIdlePayload(String sessionId, String intent) {
        Map<String, Object> payload = interruptPayload(sessionId, intent, false);
        payload.put("has_active_task", false);
        payload.put("work_stopped", true);
        payload.put("resumable", false);
        payload.put("outcome", "already_idle");
        payload.put("message", "当前会话任务已终止");
        return payload;
    }

    /**
     * Builds the answer of an interrupt request.
     *
     * @param sessionId the session whose execution was interrupted
     * @param intent the intent of the interrupt, {@code cancel} or {@code supplement}
     * @param isCancelled whether an execution was being built or running for the session
     * @return the payload of the interrupt answer
     */
    private static Map<String, Object> interruptPayload(String sessionId, String intent, boolean isCancelled) {
        // The gateway decides whether an interrupt succeeded from the event type alone, and reads accepted
        // when it closes the request; an answer without either is reported to the user as a failed stop.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.interrupt_result");
        payload.put("intent", intent);
        payload.put("success", true);
        payload.put("message", "supplement".equals(intent) ? "任务已切换" : "任务已取消");
        payload.put("accepted", true);
        // Nothing in flight is a normal outcome: the request may have finished or be waiting for an approval.
        payload.put("cancelled", isCancelled);
        payload.put("session_id", sessionId);
        return payload;
    }

    /**
     * Makes the running agent of a session stop, without waiting for its end.
     *
     * @param sessionId the session
     * @return whether an agent was being built or running
     */
    boolean stopAgent(String sessionId) {
        return routing.interrupt(sessionId);
    }

    /**
     * Reads the intent of an interrupt. Every intent stops the running request the same way; the answer
     * echoes the intent so that the gateway can tell the two apart.
     *
     * @param raw the {@code intent} parameter, may be absent
     * @return {@code cancel} or {@code supplement}
     */
    private static String interruptIntent(Object raw) {
        return raw instanceof String text && "supplement".equals(text.strip()) ? "supplement" : "cancel";
    }

    @Override
    public HandlerResult getSessionPermission(E2ARequestContext request) {
        HandlerResult rejected = permissionRequestError(request);
        if (rejected != null) {
            return rejected;
        }
        // NOT_FOUND rather than SESSION_NOT_FOUND: the WebUI reads this code to learn that the session is gone.
        Optional<SessionMetadata> session = storesOf(request).sessions().get(request.sessionId());
        if (session.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        return HandlerResult.ok(permissionAnswer(session.get().permissionSelection()));
    }

    @Override
    public HandlerResult setSessionPermission(E2ARequestContext request) {
        HandlerResult rejected = permissionRequestError(request);
        if (rejected != null) {
            return rejected;
        }
        Optional<SessionMetadata> existing = storesOf(request).sessions().get(request.sessionId());
        if (existing.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        String profile = text(request.params().get("profile"), "");
        if (!PERMISSION_PROFILES.contains(profile)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "profile must be one of " + PERMISSION_PROFILES);
        }
        if (PROFILE_AUTOMATIC.equals(profile)) {
            // agent-core has no way to approve a tool automatically, so this profile cannot be honoured.
            return HandlerResult.fail(E2AConstants.CODE_MODE_NOT_IMPLEMENTED,
                    "Permission profile is not supported: " + profile);
        }
        Integer expectedRevision = permissionRevision(request.params().get("revision"));
        if (expectedRevision == null && request.params().get("revision") != null) {
            // A boolean, a string or a fraction never matches, whatever the session's revision is.
            return HandlerResult.fail(E2AConstants.CODE_PERMISSION_CONFLICT,
                    "revision must be an integer or null");
        }
        SessionMetadata metadata = existing.get();
        // The profile takes effect when the agent of the next chat turn is assembled, so it must not change
        // while a turn runs or waits for an approval: the turn would use two policies.
        if (metadata.isProcessing() || pausedTurns.containsKey(metadata.sessionId())) {
            return HandlerResult.fail(E2AConstants.CODE_SESSION_BUSY,
                    "Session is processing a request or waiting for an approval");
        }
        SessionMetadata updated;
        try {
            // The store compares the expected revision with the current one and writes the new selection
            // inside one lock on the session, so two requests carrying the same revision cannot both succeed.
            updated = storesOf(request).sessions().updatePermissionSelection(metadata.sessionId(), expectedRevision,
                    profile).orElse(null);
        } catch (SessionStore.RevisionMismatchException mismatch) {
            return HandlerResult.fail(E2AConstants.CODE_PERMISSION_CONFLICT,
                    "revision does not match the current revision of the session");
        }
        if (updated == null) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        return HandlerResult.ok(permissionAnswer(updated.permissionSelection()));
    }

    @Override
    public HandlerResult setSessionSelection(E2ARequestContext request) {
        Optional<SessionMetadata> existing = storesOf(request).sessions().get(request.sessionId());
        if (existing.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        // The selection arrives as {type: "model"|"model_group", id: ...}; only a single model maps onto the
        // session's model field the chat chain resolves. A model group has no agent-core equivalent here.
        Object raw = request.params().get("model_selection");
        if (!(raw instanceof Map<?, ?> selection)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "model_selection is required");
        }
        String type = text(selection.get("type"), "model");
        if (!"model".equals(type)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "only a single model selection is supported, got: " + type);
        }
        String model = text(selection.get("id"), "");
        if (model.isBlank()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "model_selection.id is required");
        }
        // Resolve to the real model name before storing, with the same template-first chain session.create and
        // chat use: an enterprise tenant stores the template's model name, a personal session the config.yaml
        // one. A model that resolves to nothing is refused here rather than on the next chat turn.
        String resolvedModel;
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        if (identity != null) {
            Optional<EnterpriseAgentOptions.EnterpriseModel> enterpriseModel =
                    enterpriseOptionsOf(request).resolveModel(identity.botId(), model);
            if (enterpriseModel.isPresent()) {
                resolvedModel = enterpriseModel.get().definition().modelName();
            } else {
                Optional<ModelProfile> profile = resolveConfigModel(model);
                if (profile.isEmpty()) {
                    return HandlerResult.fail(CODE_MODEL_NOT_CONFIGURED,
                            "Requested model is not configured: " + model);
                }
                resolvedModel = profile.get().modelName();
            }
        } else {
            Optional<ModelProfile> profile = resolveConfigModel(model);
            if (profile.isEmpty()) {
                return HandlerResult.fail(CODE_MODEL_NOT_CONFIGURED,
                        "Requested model is not configured: " + model);
            }
            resolvedModel = profile.get().modelName();
        }
        SessionMetadata metadata = existing.get();
        // A model picked mid-turn would split the turn across two models; refuse it like a permission change.
        if (metadata.isProcessing() || pausedTurns.containsKey(metadata.sessionId())) {
            return HandlerResult.fail(E2AConstants.CODE_SESSION_BUSY,
                    "Session is processing a request or waiting for an approval");
        }
        SessionMetadata stored = storesOf(request).sessions().updateModel(metadata.sessionId(), resolvedModel)
                .orElse(null);
        if (stored == null) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND,
                    "Session not found: " + request.sessionId());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model_selection", Map.of("type", "model", "id", model));
        payload.put("model", resolvedModel);
        return HandlerResult.ok(payload);
    }

    /**
     * Resolves a model name against config.yaml, answering empty when it is unknown or unreadable.
     *
     * @param model the model name that is resolved
     * @return the model profile of the name, or empty when it is unknown or unreadable
     */
    private Optional<ModelProfile> resolveConfigModel(String model) {
        try {
            return models.resolve(model);
        } catch (ModelConfigException error) {
            log.warn("model configuration unreadable: {}", error.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Delegates the five configuration RPCs to the configuration handler, answering {@code METHOD_NOT_FOUND}
     * when the wiring left it out.
     *
     * @param request the request
     * @param call the configuration handler call to run
     * @return the outcome of the configuration handler
     */
    private HandlerResult viaConfig(E2ARequestContext request,
            java.util.function.Function<ConfigRequestHandler, HandlerResult> call) {
        if (configHandler == null) {
            return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                    "Method is not implemented: " + request.method());
        }
        return call.apply(configHandler);
    }

    /**
     * Delegates the nine project RPCs to a project handler built over this request's registry and session
     * storage, answering {@code METHOD_NOT_FOUND} when the wiring left the registry out.
     *
     * @param request the request
     * @param call the project handler call to run
     * @return the outcome of the project handler
     */
    private HandlerResult viaProject(E2ARequestContext request,
            java.util.function.Function<ProjectRequestHandler, HandlerResult> call) {
        ProjectRequestHandler projectHandler = storesOf(request).projectHandler();
        if (projectHandler == null) {
            return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                    "Method is not implemented: " + request.method());
        }
        return call.apply(projectHandler);
    }

    @Override
    public HandlerResult getConfig(E2ARequestContext request) {
        return viaConfig(request, config -> config.getConfig(request));
    }

    @Override
    public HandlerResult getLocale(E2ARequestContext request) {
        return viaConfig(request, config -> config.getLocale(request));
    }

    @Override
    public HandlerResult listModels(E2ARequestContext request) {
        return viaConfig(request, config -> config.listModels(request));
    }

    @Override
    public HandlerResult getModel(E2ARequestContext request) {
        return viaConfig(request, config -> config.getModel(request));
    }

    @Override
    public HandlerResult upsertModel(E2ARequestContext request) {
        return viaConfig(request, config -> config.upsertModel(request));
    }

    @Override
    public HandlerResult validateModel(E2ARequestContext request) {
        return viaConfig(request, config -> config.validateModel(request));
    }

    @Override
    public HandlerResult replaceModels(E2ARequestContext request) {
        return viaConfig(request, config -> config.replaceModels(request));
    }

    @Override
    public HandlerResult listProjects(E2ARequestContext request) {
        return viaProject(request, project -> project.listProjects(request));
    }

    @Override
    public HandlerResult getProject(E2ARequestContext request) {
        return viaProject(request, project -> project.getProject(request));
    }

    @Override
    public HandlerResult listProjectSessions(E2ARequestContext request) {
        return viaProject(request, project -> project.listProjectSessions(request));
    }

    @Override
    public HandlerResult listProjectCronSessions(E2ARequestContext request) {
        return viaProject(request, project -> project.listProjectCronSessions(request));
    }

    @Override
    public HandlerResult listPinnedSessions(E2ARequestContext request) {
        return viaProject(request, project -> project.listPinnedSessions(request));
    }

    @Override
    public HandlerResult createProject(E2ARequestContext request) {
        return viaProject(request, project -> project.createProject(request));
    }

    @Override
    public HandlerResult renameProject(E2ARequestContext request) {
        return viaProject(request, project -> project.renameProject(request));
    }

    @Override
    public HandlerResult pinProject(E2ARequestContext request) {
        return viaProject(request, project -> project.pinProject(request));
    }

    @Override
    public HandlerResult removeProject(E2ARequestContext request) {
        return viaProject(request, project -> project.removeProject(request));
    }

    @Override
    public HandlerResult restoreProject(E2ARequestContext request) {
        return viaProject(request, project -> project.restoreProject(request));
    }

    @Override
    public HandlerResult skills(E2ARequestContext request) {
        return extensions == null ? E2ARequestHandler.super.skills(request) : extensions.skills().handle(request);
    }

    @Override
    public HandlerResult mcp(E2ARequestContext request) {
        return extensions == null ? E2ARequestHandler.super.mcp(request) : extensions.mcp().handle(request);
    }

    /**
     * Delegates the thirteen permission configuration RPCs to the permission handler, answering
     * {@code METHOD_NOT_FOUND} when the wiring left it out.
     *
     * @param request the request
     * @param call the permission handler call to run
     * @return the outcome of the permission handler
     */
    private HandlerResult viaPermission(E2ARequestContext request,
            java.util.function.Function<PermissionRequestHandler, HandlerResult> call) {
        if (permissionHandler == null) {
            return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                    "Method is not implemented: " + request.method());
        }
        return call.apply(permissionHandler);
    }

    @Override
    public HandlerResult getPermissionTools(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.getPermissionTools(request));
    }

    @Override
    public HandlerResult setPermissionTools(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.setPermissionTools(request));
    }

    @Override
    public HandlerResult updatePermissionTool(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.updatePermissionTool(request));
    }

    @Override
    public HandlerResult updateUserPermissionTool(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.updateUserPermissionTool(request));
    }

    @Override
    public HandlerResult deletePermissionTool(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.deletePermissionTool(request));
    }

    @Override
    public HandlerResult getPermissionRules(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.getPermissionRules(request));
    }

    @Override
    public HandlerResult createPermissionRule(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.createPermissionRule(request));
    }

    @Override
    public HandlerResult updatePermissionRule(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.updatePermissionRule(request));
    }

    @Override
    public HandlerResult deletePermissionRule(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.deletePermissionRule(request));
    }

    @Override
    public HandlerResult getApprovalOverrides(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.getApprovalOverrides(request));
    }

    @Override
    public HandlerResult deleteApprovalOverride(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.deleteApprovalOverride(request));
    }

    @Override
    public HandlerResult getPermissionPolicy(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.getPermissionPolicy(request));
    }

    @Override
    public HandlerResult setPermissionPolicy(E2ARequestContext request) {
        return viaPermission(request, permission -> permission.setPermissionPolicy(request));
    }

    /**
     * Checks what both permission RPCs require of the request itself, in the order the reference implementation
     * uses: the envelope {@code session_id} and {@code params.session_id} must be present and equal, and the
     * request must arrive on the {@code web} channel.
     *
     * @param request the request
     * @return the failure to answer, or {@code null} when the request passes
     */
    private static HandlerResult permissionRequestError(E2ARequestContext request) {
        String envelope = request.sessionId() == null ? "" : request.sessionId().strip();
        Object nested = request.params().get("session_id");
        String inner = nested == null ? "" : String.valueOf(nested).strip();
        if (envelope.isEmpty() || !envelope.equals(inner)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "session_id is required and params.session_id must match it");
        }
        if (!DEFAULT_CHANNEL.equals(channel(request))) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "session permission is only available on the web channel");
        }
        return null;
    }

    /**
     * Converts the {@code revision} the client sent. Absent and {@code null} both mean "the session has no
     * selection yet" and come back as {@code null}; an integer comes back as itself. Any other value also comes
     * back as {@code null} while the parameter itself is not {@code null}, which is how the caller tells "not
     * sent" from "sent as the wrong type" and refuses the latter.
     *
     * @param value the raw parameter value
     * @return the revision, or {@code null} when absent, {@code null} or not an integer
     */
    private static Integer permissionRevision(Object value) {
        if (value instanceof Integer integer) {
            return integer;
        }
        if (value instanceof Number number) {
            double asDouble = number.doubleValue();
            // A fraction is not a revision, and a value beyond the int range would wrap around in intValue().
            if (asDouble == Math.rint(asDouble) && asDouble >= Integer.MIN_VALUE && asDouble <= Integer.MAX_VALUE) {
                return number.intValue();
            }
        }
        return null;
    }

    /**
     * Builds the answer the reference implementation gives, including the case of a session that has no
     * selection recorded: the profile then reads as {@code default} and the revision as {@code null}. The
     * default profile is not written to the session on a read, so the revision stays {@code null} until the
     * first {@code session.permission.set}.
     *
     * @param selection the recorded selection, or {@code null}
     * @return a mutable map ready for serialization
     */
    private static Map<String, Object> permissionAnswer(SessionMetadata.PermissionSelection selection) {
        Map<String, Object> answer = new LinkedHashMap<>();
        Map<String, Object> permissionSelection = new LinkedHashMap<>();
        permissionSelection.put("profile", selection == null ? SessionMetadata.PermissionSelection.PROFILE_DEFAULT
                : selection.profile());
        permissionSelection.put("revision", selection == null ? null : selection.revision());
        answer.put(SessionMetadata.PermissionSelection.KEY, permissionSelection);
        answer.put("ready", true);
        answer.put("read_only", false);
        return answer;
    }

    @Override
    public void chat(E2ARequestContext request, ResponseChannel channel) {
        chat(request, channel, storesOf(request), true);
    }

    /**
     * Runs one turn on a session outside the sessions of the user. No approval can be given to it: a tool call that
     * needs one fails the turn. Nothing of the session is left in this process afterwards; its files belong to the
     * caller.
     *
     * @param request a chat request on a session of the given storage
     * @param sessions storage of that session
     * @param agentRoot takes the place of the agent root of the user; the agent of a tenant is confined to the
     *                  {@code workspace} below it
     * @param channel receives the frames
     */
    void chatApart(E2ARequestContext request, SessionStore sessions, Path agentRoot, ResponseChannel channel) {
        try {
            chat(request, channel, new RequestStores(sessions, null, agentRoot), false);
        } finally {
            releaseSessionResources(request.sessionId());
            RuntimePromptContextRegistry.remove(request.sessionId());
        }
    }

    /**
     * Returns the model a request asks for: the one it names, else that of the session it was sent from.
     *
     * @param request any request
     * @return the model name, empty for the default model
     */
    String requestedModel(E2ARequestContext request) {
        return text(request.params().get("model_name"),
                authorizedSession(request).map(SessionMetadata::model).orElse(""));
    }

    private void chat(E2ARequestContext request, ResponseChannel channel, RequestStores stores,
            boolean canAskForApproval) {
        Optional<SessionMetadata> session = authorizedSession(request, stores.sessions());
        if (session.isEmpty()) {
            sendErrorAndClose(channel, request, E2AConstants.CODE_SESSION_NOT_FOUND,
                    "Session not found: " + request.sessionId());
            return;
        }
        SessionMetadata metadata = session.get();
        String userText = queryText(request);
        PausedTurn paused = pausedTurns.get(metadata.sessionId());
        boolean isResume = paused != null && isApprovalAnswer(request);
        if (userText.isBlank() && !isResume) {
            sendErrorAndClose(channel, request, E2AConstants.CODE_BAD_REQUEST, "query or content is required");
            return;
        }
        ModelSelection selection = selectModel(text(request.params().get("model_name"), metadata.model()), metadata,
                request);
        if (selection == null) {
            sendErrorAndClose(channel, request, CODE_MODEL_NOT_CONFIGURED, "Agent model is not configured");
            return;
        }
        ChatExtensionParams chosen = ChatExtensionParams.from(request, selection.metadata().sessionEquipment());
        runTurn(new ChatTurn(request, channel, stores, selection, new TurnInput(userText, chosen,
                isResume ? Optional.of(paused) : Optional.empty(), canAskForApproval)));
    }

    /**
     * Equips a turn whose request is valid, starts it and runs it to its end.
     *
     * @param turn the turn
     */
    private void runTurn(ChatTurn turn) {
        E2ARequestContext request = turn.request();
        ResponseChannel channel = turn.channel();
        TurnInput input = turn.input();
        String sessionId = turn.sessionId();
        List<String> mcpNames = input.mcpNames();
        ChunkEventMapper mapper;
        TurnEquipment equipment;
        try {
            mapper = eventMapper(turn.selection().profile(), sessionId);
            // Resolved before anything is stored: a turn that cannot be equipped leaves no trace in the session.
            equipment = extensions == null ? TurnEquipment.NONE : extensions.equipment().resolve(request, mcpNames);
        } catch (RuntimeException error) {
            sendErrorAndClose(channel, request, E2AConstants.CODE_AGENT_EXECUTION_ERROR, error.getMessage());
            return;
        }
        ChatExecution execution = new ChatExecution(sessionId, request.requestId(), channel(request), turn.store(),
                orchestrator, mapper, channel, input.isResume(), request.tenantIdentity() != null,
                input.canAskForApproval()
                        ? ended -> pausedTurns.put(sessionId, new PausedTurn(ended.pendingInteraction(), mcpNames))
                        : null);
        startTurn(turn, execution, mapper, equipment).ifPresent(serve -> execute(turn, execution, serve));
    }

    /**
     * Records the message, marks the session as processing and binds what the agent of the turn is built from. A
     * failure is answered on the channel and leaves the session ready for the next message.
     *
     * @param turn the turn
     * @param execution the execution that receives the new state of the session
     * @param mapper the event mapper, which receives the estimated size of the prompt
     * @param equipment the skills and MCP servers of the turn
     * @return the request for the orchestrator, empty when the turn could not be started
     */
    private Optional<ServeRequest> startTurn(ChatTurn turn, ChatExecution execution, ChunkEventMapper mapper,
            TurnEquipment equipment) {
        E2ARequestContext request = turn.request();
        TurnInput input = turn.input();
        SessionStore store = turn.store();
        String sessionId = turn.sessionId();
        boolean isProcessing = false;
        try {
            List<HistoryRecord> previous = input.isResume() ? List.of()
                    : store.recentHistory(sessionId, HISTORY_WINDOW);
            if (!input.isResume()) {
                store.appendHistory(sessionId, userRecord(request, input.userText(), input.chosen().skills()));
            }
            execution.accept(store.markProcessing(sessionId, true));
            isProcessing = true;
            ServeRequest serve = serveRequest(turn, previous);
            mapper.setEstimatedTokens(new HarnessTokenEstimator().estimate(serve));
            input.resumed().ifPresent(paused -> addApprovalResults(serve, paused, request, sessionId));
            RuntimePromptContextRegistry.put(runtimePromptContext(turn.metadata(), request));
            routing.bind(turn.selection().profile(), equipment, equipmentUpdate(store, turn.metadata(),
                    input.chosen()), turn.channel()::isCancelled, serve.getConversationId());
            return Optional.of(serve);
        } catch (RuntimeException error) {
            if (isProcessing) {
                clearProcessing(store, sessionId);
            }
            sendErrorAndClose(turn.channel(), request, E2AConstants.CODE_AGENT_EXECUTION_ERROR, error.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Builds the request for the orchestrator: the workspace and the model of the session, and the conversation.
     *
     * @param turn the turn
     * @param previous the conversation before the message, not used by a resumed turn
     * @return the request, without messages when the turn is resumed
     */
    private ServeRequest serveRequest(ChatTurn turn, List<HistoryRecord> previous) {
        TurnInput input = turn.input();
        ServeRequest serve = E2AServeBridge.toServeRequest(turn.request());
        serve.setStream(true);
        applySessionWorkspace(serve, turn.metadata(), turn.selection().requestTimeout(), turn.request());
        if (!input.canAskForApproval()) {
            serve.getMetadata().put(SINGLE_USE_KEY, true);
        }
        serve.setMessages(input.isResume() ? List.of()
                : conversationMessages(previous, input.chosen().modelText(input.userText())));
        return serve;
    }

    /**
     * Hands the decisions of the user to the tool calls that wait for them. The paused turn is used up by this.
     *
     * @param serve the request for the orchestrator
     * @param paused the turn that waits for the approval
     * @param request the request that carries the answers
     * @param sessionId the session of the paused turn
     */
    private void addApprovalResults(ServeRequest serve, PausedTurn paused, E2ARequestContext request,
            String sessionId) {
        Map<String, Object> serveMetadata = new LinkedHashMap<>(serve.getMetadata());
        serveMetadata.put("runtime.remoteToolResults", approvalResults(paused.interaction(),
                request.params().get("answers")));
        pausedTurns.remove(sessionId);
        serve.setMetadata(serveMetadata);
    }

    /**
     * Runs a started turn, within the workspace of its tenant when it has one.
     *
     * @param turn the turn
     * @param execution the execution that reports the turn to its channel
     * @param serve the request for the orchestrator
     */
    private void execute(ChatTurn turn, ChatExecution execution, ServeRequest serve) {
        E2ARequestContext request = turn.request();
        String sessionId = turn.sessionId();
        boolean hasA4p = a4pHandler != null;
        if (hasA4p) {
            Object profileRaw = serve.getMetadata().get(SessionMetadata.PermissionSelection.KEY);
            String profile = profileRaw == null ? SessionMetadata.PermissionSelection.PROFILE_DEFAULT
                    : String.valueOf(profileRaw);
            A4PExecutionRegistry.TurnInput input = new A4PExecutionRegistry.TurnInput(request.requestId(),
                    sessionId, channel(request), "", request.userId(), request.metadata(), request.params(),
                    request.method());
            A4PExecutionData data = A4PExecutionRegistry.build(input);
            A4PRuntime runtime = a4pHandler.runtime();
            runtime.activate(data);
            A4PRequestHandler.TurnConfig config = a4pHandler.resolveTurnConfig(request, sessionId, profile);
            runtime.bindSessionConfig(sessionId, config.a4p(), config.permissions(), request.requestId());
        }
        try {
            E2ARequestContext.TenantIdentity tenant = request.tenantIdentity();
            if (tenant == null) {
                // The personal edition has no tenant to confine to: the agent works in its own workspace.
                execution.run(serve);
                return;
            }
            // The tenant workspace is bound for the whole turn: the tools the agent runs on this thread confine to
            // the tenant's directories, and the binding is restored before the thread serves the next request.
            Path agentRoot = turn.stores().agentRoot();
            String agentId = "";
            if (serve.getMetadata().get("agent_identity") instanceof Map<?, ?> identity
                    && identity.get("agent_id") instanceof String text) {
                agentId = text;
            }
            try (EnterpriseRequestScope scope = EnterpriseRequestScope.open(tenant.groupId(), tenant.botId(),
                    tenant.userId(), agentId, agentRoot.resolve("workspace"))) {
                execution.run(serve);
            }
        } finally {
            if (hasA4p) {
                a4pHandler.runtime().unbindSessionConfig(sessionId, request.requestId());
                a4pHandler.runtime().release(sessionId, request.requestId());
            }
        }
    }

    private ChunkEventMapper eventMapper(ModelProfile profile, String sessionId) {
        int contextWindow = HarnessContextWindowResolver.resolve(profile.modelName());
        return extensions == null ? new HarnessChunkEventMapper(contextWindow, profile.modelName(), sessionId)
                : new HarnessChunkEventMapper(contextWindow, profile.modelName(), sessionId, extensions.tokens());
    }

    /**
     * Returns the write that records the equipment the message selected. The routing handler runs it once the agent
     * of the turn is built, so a selection whose MCP servers cannot be connected is never recorded, as in Python: the
     * session keeps the last selection that worked. An approval answer records its selection too, although the resumed
     * turn does not use it: the user's change applies from the next message on.
     *
     * @param store session storage of the request
     * @param metadata the session before the turn
     * @param chosen what the message selected
     * @return the write, without effect when the message changes nothing
     */
    private static Runnable equipmentUpdate(SessionStore store, SessionMetadata metadata, ChatExtensionParams chosen) {
        return () -> {
            if (chosen.isEquipmentSent() && !chosen.equipment().equals(metadata.sessionEquipment())) {
                store.updateSessionEquipment(metadata.sessionId(), chosen.equipment());
            }
        };
    }

    /**
     * Builds the history record of a user message: the text the user typed and, as in Python, the chosen skills, from
     * which the WebUI redraws them.
     *
     * @param request the request that carries the message
     * @param userText the text the user typed
     * @param skills the skills chosen for the message
     * @return the history record of the user message
     */
    private static HistoryRecord userRecord(E2ARequestContext request, String userText, List<String> skills) {
        HistoryRecord plain = HistoryRecord.user(request.requestId(), channel(request), userText, now());
        if (skills.isEmpty()) {
            return plain;
        }
        Map<String, Object> payload = new LinkedHashMap<>(plain.eventPayload());
        payload.put("skills", skills);
        return new HistoryRecord(plain.id(), plain.role(), plain.requestId(), plain.channelId(), plain.timestamp(),
                plain.content(), plain.eventType(), plain.terminalStatus(), plain.reasoningContent(),
                plain.reasoningUpdatedAt(), payload);
    }

    /**
     * Clears the processing flag of a turn that failed before it ran, so the session can be used again.
     *
     * @param store the storage that holds the session
     * @param sessionId the session whose processing flag is cleared
     */
    private static void clearProcessing(SessionStore store, String sessionId) {
        try {
            store.markProcessing(sessionId, false);
        } catch (RuntimeException error) {
            log.warn("Could not clear the processing flag, session_id={}", sessionId, error);
        }
    }

    /**
     * Resolves the model of one chat turn (design D7; the enterprise edition answers the open item O10). An
     * enterprise request resolves its model from the instance's bound templates first; config.yaml only
     * applies when no template answers, so a personal edition and an unbound instance keep their behaviour.
     * The timeout of the model template travels with the selection: only a model that came from the templates
     * limits the request time, the timeout of a config.yaml model keeps the meaning it has today.
     *
     * @param requestedModel the model the request or session asked for, may be blank
     * @param metadata the session whose model is the fallback name
     * @param request the request, for its tenant identity
     * @return the selection, null when neither source resolves a model
     */
    private ModelSelection selectModel(String requestedModel, SessionMetadata metadata, E2ARequestContext request) {
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        if (identity != null) {
            Optional<EnterpriseAgentOptions.EnterpriseModel> enterpriseModel =
                    enterpriseOptionsOf(request).resolveModel(identity.botId(), requestedModel);
            if (enterpriseModel.isPresent()) {
                EnterpriseAgentOptions.EnterpriseModel model = enterpriseModel.get();
                LlmModelCatalog.ModelDefinition definition = model.definition();
                ModelProfile profile = new ModelProfile(definition.modelName(), definition.apiBase(),
                        definition.apiKey(), definition.provider(), YamlModelConfigReader.DEFAULT_TEMPERATURE,
                        YamlModelConfigReader.DEFAULT_TOP_P, model.timeout(), definition.shouldVerifySsl(),
                        "", "", true, 0);
                return new ModelSelection(profile, metadata, model.timeout());
            }
        }
        Optional<ModelProfile> selected;
        try {
            selected = models.resolve(requestedModel);
        } catch (ModelConfigException error) {
            log.warn("model configuration unreadable: {}", error.getMessage());
            return null;
        }
        if (selected.isEmpty()) {
            return null;
        }
        return new ModelSelection(selected.get(), metadata, null);
    }

    /**
     * The enterprise configuration source a request consults: a request that names an Agent reads the Agent
     * template past its cache, so a change made on the management side applies to it.
     *
     * @param request the request that consults the enterprise configuration
     * @return the enterprise configuration source the request consults
     */
    private EnterpriseAgentOptions enterpriseOptionsOf(E2ARequestContext request) {
        return EnterpriseIdentityStore.namesAnAgent(request.metadata())
                ? enterpriseOptions.forAgentIdentity() : enterpriseOptions;
    }

    private void applySessionWorkspace(ServeRequest request, SessionMetadata session, Duration requestTimeout,
            E2ARequestContext source) {
        Map<String, Object> metadata = request.getMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(request.getMetadata());
        String projectDirectory = projectDirectory(session.projectDir(), session.sessionId(), source);
        metadata.put("project_id", session.projectId());
        metadata.put("project_dir", projectDirectory);
        metadata.put("workspace_dir", projectDirectory);
        metadata.put("mode", session.mode());
        metadata.put("work_mode", session.workMode());
        if (requestTimeout != null) {
            // The model came from an enterprise template, whose timeout replaces the default request time.
            metadata.put(MODEL_TIMEOUT_SECONDS_KEY, requestTimeout.toSeconds());
        }
        if (source.tenantIdentity() != null) {
            // The tenant the agent of this request belongs to, for the pool that keeps agents per tenant.
            metadata.put(TENANT_KEY_KEY, TenantKey.of(source.tenantIdentity().groupId(),
                    source.tenantIdentity().botId(), source.tenantIdentity().userId()));
        }
        // The agent of this turn is assembled from the profile recorded at this moment, which is why the profile
        // cannot change while a turn runs. Only the name travels to the assembly, never an agent-core type.
        // Scheduled runs are unattended. In the personal edition a run without A4P preauthorization goes
        // outside the interactive permission flow, so no tool waits for a human approval that can never arrive.
        // A run that keeps the profile relies on the A4P gate: a call an A4P token covers is let through and any
        // other call the policy asks about fails closed. An enterprise run always keeps the profile, because its
        // guardrail does not depend on A4P.
        boolean isCronSession = (session.cronId() != null && !session.cronId().isBlank())
                || (session.sessionId() != null && session.sessionId().startsWith("cron-"));
        boolean shouldKeepDefaultForA4p = isCronSession && a4pHandler != null
                && a4pHandler.shouldKeepDefaultPermissionForCron(source, session.sessionId());
        String profile = isCronSession && !shouldKeepDefaultForA4p
                ? SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS
                : session.permissionSelection() == null
                        ? SessionMetadata.PermissionSelection.PROFILE_DEFAULT
                        : session.permissionSelection().profile();
        metadata.put(SessionMetadata.PermissionSelection.KEY, profile);
        request.setMetadata(metadata);
    }

    private String projectDirectory(String configured, String sessionId, E2ARequestContext request) {
        if (configured == null || configured.isBlank()) {
            // The default project directory lies under the workspace of the tenant the request belongs to;
            // the personal edition has no tenant and keeps the personal workspace under the agent home.
            Path tenantWorkspace = request != null && request.tenantIdentity() != null
                    ? SessionPaths.enterprise(agentHome, TenantKey.of(request.tenantIdentity().groupId(),
                            request.tenantIdentity().botId(), request.tenantIdentity().userId())).workspaceRoot()
                    : agentHome.resolve("workspace");
            return tenantWorkspace.resolve("projects").resolve(sessionId).toString();
        }
        return Path.of(configured.strip()).toAbsolutePath().normalize().toString();
    }

    private RuntimePromptContext runtimePromptContext(SessionMetadata metadata, E2ARequestContext request) {
        Map<String, Object> params = request.params();
        String language;
        E2ARequestContext.TenantIdentity tenant = request.tenantIdentity();
        if (tenant != null && workspace != null) {
            // The enterprise edition answers in the explicit turn language when the request names one, and
            // otherwise in the language of the user preference chain.
            language = workspace.preferredLanguage(tenantKeyOf(request), tenant.userId(),
                    params.get("preferred_response_language"), params.get("content"));
        } else {
            language = text(params.get("preferred_response_language"), text(params.get("language"), DEFAULT_LANGUAGE));
        }
        List<String> availableModels;
        try {
            availableModels = models.profiles().stream().filter(ModelProfile::configured)
                    .map(ModelProfile::modelName).distinct().toList();
        } catch (ModelConfigException error) {
            availableModels = List.of();
        }
        return new RuntimePromptContext(metadata.sessionId(), metadata.model(), availableModels, metadata.mode(),
                metadata.workMode(), language, channel(request), Path.of(projectDirectory(metadata.projectDir(),
                metadata.sessionId(), request)), agentHome.resolve("workspace"), agentHome.resolve("config"),
                extensions == null ? agentHome.resolve("skills")
                        : extensions.paths().resolve(request).skillsDirectory());
    }

    private static List<Map<String, Object>> conversationMessages(List<HistoryRecord> previous, String userText) {
        List<Map<String, Object>> messages = new ArrayList<>();
        List<Map<String, Object>> pendingToolCalls = new ArrayList<>();
        StringBuilder pendingToolReasoning = new StringBuilder();
        Set<String> emittedToolCallIds = new java.util.HashSet<>();
        for (HistoryRecord record : previous) {
            if ("user".equals(record.role())) {
                flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
                if (!record.content().isBlank()) {
                    messages.add(Map.of("role", "user", "content", record.content()));
                }
                continue;
            }
            if ("chat.tool_call".equals(record.eventType())) {
                Map<String, Object> call = openAiToolCall(record.eventPayload());
                if (!call.isEmpty()) {
                    pendingToolCalls.add(call);
                }
                if (!record.reasoningContent().isBlank()) {
                    pendingToolReasoning.append(record.reasoningContent());
                }
                continue;
            }
            if ("chat.tool_result".equals(record.eventType())) {
                flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
                String toolCallId = firstText(record.eventPayload(), "tool_call_id", "toolCallId", "id");
                if (!toolCallId.isBlank() && emittedToolCallIds.contains(toolCallId)) {
                    Map<String, Object> toolMessage = new LinkedHashMap<>();
                    toolMessage.put("role", "tool");
                    toolMessage.put("tool_call_id", toolCallId);
                    toolMessage.put("content", firstText(record.eventPayload(), "result", "content", "output"));
                    messages.add(toolMessage);
                }
                continue;
            }
            flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
            if (!record.content().isBlank() || !record.reasoningContent().isBlank()) {
                Map<String, Object> assistant = new LinkedHashMap<>();
                assistant.put("role", "assistant");
                assistant.put("content", record.content());
                if (!record.reasoningContent().isBlank()) {
                    assistant.put("reasoning_content", record.reasoningContent());
                }
                messages.add(assistant);
            }
        }
        flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
        messages.add(Map.of("role", "user", "content", userText));
        return messages;
    }

    private static void flushToolCalls(List<Map<String, Object>> messages, List<Map<String, Object>> pendingToolCalls,
            Set<String> emittedToolCallIds, StringBuilder reasoning) {
        if (pendingToolCalls.isEmpty()) {
            return;
        }
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", "");
        assistant.put("tool_calls", List.copyOf(pendingToolCalls));
        if (!reasoning.isEmpty()) {
            assistant.put("reasoning_content", reasoning.toString());
        }
        messages.add(assistant);
        for (Map<String, Object> call : pendingToolCalls) {
            String id = text(call.get("id"), "");
            if (!id.isBlank()) {
                emittedToolCallIds.add(id);
            }
        }
        pendingToolCalls.clear();
        reasoning.setLength(0);
    }

    private static Map<String, Object> openAiToolCall(Map<String, Object> payload) {
        Object nested = payload.get("tool_call");
        Map<?, ?> call = nested instanceof Map<?, ?> map ? map : payload;
        String id = firstText(call, "id", "tool_call_id", "toolCallId");
        String name = firstText(call, "name", "tool_name");
        if (id.isBlank() || name.isBlank()) {
            return Map.of();
        }
        Object arguments = call.get("arguments");
        String serializedArguments;
        if (arguments instanceof String value) {
            serializedArguments = value;
        } else {
            serializedArguments = toJsonString(arguments == null ? Map.of() : arguments);
        }
        return Map.of("id", id, "type", text(call.get("type"), "function"),
                "function", Map.of("name", name, "arguments", serializedArguments));
    }

    private static String toJsonString(Object value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return "{}";
        }
    }

    private static String firstText(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    /**
     * Translates the user's answers into the decision of each tool call the approval is about. The answer is
     * resolved to one of the four actions of the reference implementation, in its vocabulary, and that action
     * is what the permission rail reads when the call resumes. An answer that names no action counts as a
     * rejection, so a choice the front end sends that is not in the vocabulary refuses the call rather than
     * running it; the warning makes such a mismatch visible.
     *
     * @param pending the approval the answers belong to
     * @param rawAnswers the {@code answers} of the resume request
     * @return the decision of each tool call id
     */
    static Map<String, Object> approvalResults(PendingInteraction pending, Object rawAnswers) {
        String action = approvalAction(rawAnswers);
        Map<String, Object> results = new LinkedHashMap<>();
        for (String toolCallId : pending.toolCallIds()) {
            results.put(toolCallId, action);
        }
        return results;
    }

    /**
     * The action the first answer names; {@code reject} when the answer names none.
     *
     * @param rawAnswers the {@code answers} of the request, as the gateway relayed them
     * @return the action the first answer names, or {@code reject}
     */
    private static String approvalAction(Object rawAnswers) {
        if (!(rawAnswers instanceof List<?> answers) || answers.isEmpty()) {
            return HarnessPermissionRail.REJECT;
        }
        List<String> values = new ArrayList<>();
        for (Object answer : answers) {
            if (answer instanceof Map<?, ?> map) {
                Object options = map.get("selected_options");
                if (options instanceof List<?> selected) {
                    selected.forEach(value -> values.add(text(value, "")));
                }
                values.add(text(map.get("custom_input"), ""));
            } else if (answer != null) {
                values.add(String.valueOf(answer));
            }
        }
        for (String value : values) {
            String action = HarnessPermissionRail.resolveAction(value);
            if (action != null) {
                return action;
            }
        }
        if (!values.isEmpty() && values.stream().anyMatch(value -> !value.isBlank())) {
            log.warn("approval answer names no action, the call is rejected: {}", values);
        }
        return HarnessPermissionRail.REJECT;
    }

    /**
     * Resolves a scheduled task's project binding against this server's project registry, mirroring Python
     * {@code project_queries.resolve_cron_binding}: explicit default ids map to their work mode; a real project
     * id must exist and be visible and contributes its stored work mode; without one, a visible project whose
     * directory matches {@code project_dir} is used, and otherwise the default project of the requested work
     * mode is returned.
     *
     * @param request the request carrying optional {@code work_mode}, {@code project_id} and {@code project_dir}
     * @return the resolved {@code project_id} and {@code work_mode}
     */
    @Override
    public HandlerResult resolveCronProjectBinding(E2ARequestContext request) {
        Map<String, Object> params = request.params();
        Optional<String> inputMode = resolveCronInputMode(params, channel(request));
        if (inputMode.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "invalid work_mode: " + params.get("work_mode"));
        }
        String rawProjectId = text(params.get("project_id"), "").trim();
        RequestStores stores = storesOf(request);
        if (WorkMode.DEFAULT_PROJECT_ID_WORK.equals(rawProjectId)
                || WorkMode.DEFAULT_PROJECT_ID_CODE.equals(rawProjectId)) {
            return cronBinding(rawProjectId, defaultModeOf(rawProjectId));
        }
        if (!rawProjectId.isEmpty()) {
            return resolveCronBindingById(stores, rawProjectId);
        }
        String projectDir = text(params.get("project_dir"), "").trim();
        if (!projectDir.isEmpty()) {
            return resolveCronBindingByDirectory(stores, projectDir, inputMode.get());
        }
        String defaultId = WorkMode.resolveDefaultProjectId(inputMode.get());
        return cronBinding(defaultId, defaultModeOf(defaultId));
    }

    private static Optional<String> resolveCronInputMode(Map<String, Object> params, String channelId) {
        Object rawMode = params.get("work_mode");
        if (rawMode == null || (rawMode instanceof String modeText && modeText.isBlank())) {
            return Optional.of("tui".equalsIgnoreCase(channelId)
                    ? WorkMode.DEFAULT_TUI_WORK_MODE : WorkMode.DEFAULT_WEB_WORK_MODE);
        }
        String inputMode = String.valueOf(rawMode).trim().toLowerCase(Locale.ROOT);
        return WorkMode.SUPPORTED_WORK_MODES.contains(inputMode) ? Optional.of(inputMode) : Optional.empty();
    }

    private static HandlerResult resolveCronBindingById(RequestStores stores, String rawProjectId) {
        if (stores.projects() == null) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "project_id requires a project registry, which is not configured");
        }
        // Python get_project_by_id scans the registry and answers not-found for an unknown or
        // malformed id alike, so a malformed id is NOT_FOUND here too, not BAD_REQUEST.
        Optional<ProjectMetadata> found = findProject(stores.projects(), rawProjectId);
        if (found.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND, "project not found: '" + rawProjectId + "'");
        }
        ProjectMetadata project = found.get();
        if (project.isHidden()) {
            return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND, "project is hidden: " + rawProjectId);
        }
        if (!WorkMode.SUPPORTED_WORK_MODES.contains(project.workMode())) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "cron is not supported for work_mode: " + project.workMode());
        }
        return cronBinding(project.projectId(), project.workMode());
    }

    private static Optional<ProjectMetadata> findProject(ProjectStore registry, String projectId) {
        for (ProjectMetadata candidate : registry.list(true)) {
            if (candidate.projectId().equals(projectId)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static HandlerResult resolveCronBindingByDirectory(RequestStores stores, String projectDir,
            String inputMode) {
        Path requestedDir;
        try {
            Path parsed = Path.of(projectDir);
            if (!parsed.isAbsolute()) {
                return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                        "project_dir must be an absolute path: " + projectDir);
            }
            requestedDir = parsed.toAbsolutePath().normalize();
        } catch (java.nio.file.InvalidPathException invalid) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "invalid project_dir: " + projectDir);
        }
        String defaultId = WorkMode.resolveDefaultProjectId(inputMode);
        if (stores.projects() == null) {
            return cronBinding(defaultId, defaultModeOf(defaultId));
        }
        Optional<ProjectMetadata> matched = findProjectByDirectory(stores.projects(), requestedDir, inputMode);
        if (matched.isPresent()) {
            ProjectMetadata project = matched.get();
            if (!WorkMode.SUPPORTED_WORK_MODES.contains(project.workMode())) {
                return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                        "cron is not supported for work_mode: " + project.workMode());
            }
            return cronBinding(project.projectId(), project.workMode());
        }
        return cronBinding(defaultId, defaultModeOf(defaultId));
    }

    private static Optional<ProjectMetadata> findProjectByDirectory(ProjectStore registry, Path requestedDir,
            String inputMode) {
        for (ProjectMetadata project : registry.list(false)) {
            if (project.projectDir().isEmpty() || !project.workMode().equals(inputMode)) {
                continue;
            }
            try {
                if (Path.of(project.projectDir()).toAbsolutePath().normalize().equals(requestedDir)) {
                    return Optional.of(project);
                }
            } catch (java.nio.file.InvalidPathException ignored) {
                // A malformed directory of another project does not match the requested one.
            }
        }
        return Optional.empty();
    }

    private static String defaultModeOf(String projectId) {
        return WorkMode.DEFAULT_PROJECT_ID_CODE.equals(projectId)
                ? WorkMode.DEFAULT_TUI_WORK_MODE : WorkMode.DEFAULT_WEB_WORK_MODE;
    }

    private static HandlerResult cronBinding(String projectId, String workMode) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project_id", projectId);
        result.put("work_mode", workMode);
        return HandlerResult.ok(result);
    }

    /**
     * Returns the public Zen model rows; this AgentServer has no Zen catalog, so the list is empty.
     *
     * @param request the request, which carries no business parameters
     * @return {@code models}, always empty
     */
    @Override
    public HandlerResult zenEntries(E2ARequestContext request) {
        return HandlerResult.ok(Map.of("models", List.of()));
    }

    /**
     * Deletes the persisted execution sessions whose metadata names {@code cron_id}, mirroring Python
     * {@code cron.sessions.delete}. Sessions that are processing are reported as {@code SESSION_BUSY}.
     *
     * @param request carrying {@code cron_id}
     * @return the deletion counts and per-session results
     */
    @Override
    public HandlerResult deleteCronSessions(E2ARequestContext request) {
        String cronId = text(request.params().get("cron_id"), "").trim();
        if (cronId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "cron_id is required");
        }
        RequestStores stores = storesOf(request);
        List<SessionMetadata> matching = findCronSessions(stores.sessions(), cronId);
        List<Map<String, Object>> results = new ArrayList<>();
        int succeeded = 0;
        int failed = 0;
        for (SessionMetadata metadata : matching) {
            Map<String, Object> item = deleteCronSession(stores.sessions(), metadata);
            if (Boolean.TRUE.equals(item.get("ok"))) {
                rememberDeletedSession(metadata.sessionId());
                succeeded++;
            } else {
                failed++;
            }
            results.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cron_id", cronId);
        result.put("succeeded_count", succeeded);
        result.put("failed_count", failed);
        result.put("results", results);
        return HandlerResult.ok(result);
    }

    private static List<SessionMetadata> findCronSessions(SessionStore sessions, String cronId) {
        List<SessionMetadata> matching = new ArrayList<>();
        int offset = 0;
        int pageSize = 200;
        while (true) {
            SessionPage page = sessions.list(pageSize, offset);
            List<SessionMetadata> items = page.sessions();
            for (SessionMetadata metadata : items) {
                if (cronId.equals(metadata.cronId())) {
                    matching.add(metadata);
                }
            }
            offset += items.size();
            if (items.isEmpty() || offset >= page.total()) {
                break;
            }
        }
        return matching;
    }

    private Map<String, Object> deleteCronSession(SessionStore sessions, SessionMetadata metadata) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("session_id", metadata.sessionId());
        boolean isOk = false;
        try {
            if (metadata.isProcessing()) {
                // Python delete accepts a running cron session and stops its runtime;
                // interrupt the turn and wait briefly for it to unwind before removal.
                routing.interrupt(metadata.sessionId());
                pausedTurns.remove(metadata.sessionId());
                waitForIdle(sessions, metadata.sessionId(), 5000L);
            }
            if (sessions.delete(metadata.sessionId())) {
                isOk = true;
            } else {
                item.put("code", E2AConstants.CODE_NOT_FOUND);
                item.put("error", "session not found: " + metadata.sessionId());
            }
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException deleteError) {
            item.put("code", "DELETE_FAILED");
            item.put("error", deleteError.getMessage() == null ? "delete failed" : deleteError.getMessage());
        }
        item.put("ok", isOk);
        return item;
    }

    private static void waitForIdle(SessionStore sessions, String sessionId, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            Optional<SessionMetadata> current = sessions.get(sessionId);
            if (current.isEmpty() || !current.get().isProcessing()) {
                return;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(50L);
            } catch (InterruptedException interrupted) {
                log.debug("waitForIdle interrupted sessionId={}", sessionId);
                return;
            }
        }
    }

    /**
     * Appends a platform-written assistant record to a session's history, mirroring Python
     * {@code history.append_record} for the cron failure note. A repeated {@code request_id} for the same
     * role is ignored, and a session without a title takes {@code title} when the request names one.
     *
     * @param request carrying {@code session_id}, {@code content}, optional {@code role}, {@code event_type},
     *                {@code request_id}, {@code channel_id}, {@code title} and {@code timestamp}
     * @return the acknowledgement with the session identifier
     */
    @Override
    public HandlerResult appendHistoryRecord(E2ARequestContext request) {
        Map<String, Object> params = request.params();
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = text(params.get("session_id"), "");
        }
        if (sessionId.isBlank()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "session_id is required");
        }
        RequestStores stores = storesOf(request);
        Optional<SessionMetadata> found = ownedSession(stores.sessions(), sessionId, request);
        if (found.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_SESSION_NOT_FOUND, "Session not found: " + sessionId);
        }
        String content = text(params.get("content"), "");
        if (content.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "content is required");
        }
        appendPlatformRecord(stores.sessions(), sessionId, request, content);
        if (found.get().title().isEmpty()) {
            String title = text(params.get("title"), "");
            if (!title.isEmpty()) {
                stores.sessions().rename(sessionId, title);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("session_id", sessionId);
        return HandlerResult.ok(result);
    }

    private static Optional<SessionMetadata> ownedSession(SessionStore sessions, String sessionId,
            E2ARequestContext request) {
        try {
            return sessions.get(sessionId).filter(value -> ownedBy(value, requester(request)));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static void appendPlatformRecord(SessionStore sessions, String sessionId,
            E2ARequestContext request, String content) {
        Map<String, Object> params = request.params();
        String role = text(params.get("role"), "assistant");
        String requestId = text(params.get("request_id"), request.requestId() == null ? "" : request.requestId());
        // Python keys idempotency on "history.append_record:{request_id}:{role}", separate from the
        // chat turn's own assistant record of the same request, so the id carries the source too.
        String recordId = requestId + ":history.append_record:" + role;
        boolean isDuplicate = sessions.recentHistory(sessionId, 50).stream()
                .anyMatch(record -> recordId.equals(record.id()));
        if (isDuplicate) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream_id", requestId);
        payload.put("sequence", 0);
        if (Boolean.TRUE.equals(params.get("cron_failure_record"))) {
            payload.put("cron_failure_record", true);
            payload.put("error", content);
        }
        String mode = text(params.get("mode"), "");
        if (!mode.isEmpty()) {
            payload.put("mode", mode);
        }
        String channelId = text(params.get("channel_id"), channel(request));
        String eventType = text(params.get("event_type"), "chat.final");
        String status = "chat.error".equals(eventType) ? "error" : "complete";
        double timestamp = params.get("timestamp") instanceof Number number ? number.doubleValue() : now();
        HistoryRecord record = new HistoryRecord(recordId, role, requestId, channelId, timestamp,
                content, eventType, status, "", 0.0D, payload);
        sessions.appendHistory(sessionId, record);
    }

    @Override
    public HandlerResult handleA4P(E2ARequestContext request) {
        if (a4pHandler == null) {
            return E2ARequestHandler.super.handleA4P(request);
        }
        return a4pHandler.handle(request);
    }

    @Override
    public HandlerResult handleScheduled(E2ARequestContext request) {
        String method = request.method() == null ? "" : request.method();
        Map<String, Object> params = new LinkedHashMap<>(request.params());
        if (method.startsWith("cron.job.")) {
            if (cronDispatcher == null) {
                return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, "cron not available");
            }
            E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
            if (identity != null) {
                putIfBlank(params, "group_id", identity.groupId());
                putIfBlank(params, "bot_id", identity.botId());
                putIfBlank(params, "user_id", identity.userId());
            }
            Map<String, Object> body = cronDispatcher.handle(method, params,
                    request.sessionId() == null ? "" : request.sessionId(), requester(request));
            return scheduledResult(body);
        }
        if ("heartbeat.job".equals(method)) {
            if (heartbeatHandler == null) {
                return HandlerResult.fail("SERVICE_UNAVAILABLE", "heartbeat not available");
            }
            // The Gateway heartbeat controller sends one action envelope:
            // {@code {action, data}} under {@code heartbeat.job}, as Python AgentServer does.
            return heartbeatActionResult(heartbeatHandler, params, request.sessionId());
        }
        if (method.startsWith("heartbeat.job.")) {
            if (heartbeatHandler == null) {
                return HandlerResult.fail("SERVICE_UNAVAILABLE", "heartbeat not available");
            }
            Map<String, Object> body = heartbeatHandler.handle(method, params, request.sessionId(), false);
            return scheduledResult(body);
        }
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + method);
    }

    private static HandlerResult heartbeatActionResult(HeartbeatJobMethodHandler heartbeatHandler,
            Map<String, Object> params, String accessSessionId) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (params.get("data") instanceof Map<?, ?> raw) {
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                if (entry.getKey() != null) {
                    data.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        // The action envelope names the job job_id, while the dotted handler reads id.
        if (!data.containsKey("id") && data.get("job_id") != null) {
            data.put("id", data.get("job_id"));
        }
        String action = text(params.get("action"), "").trim();
        Map<String, Object> body = heartbeatHandler.handle("heartbeat.job." + action, data,
                accessSessionId, false);
        if (Boolean.TRUE.equals(body.get("ok"))) {
            Map<String, Object> result = new LinkedHashMap<>();
            Object payload = body.get("payload");
            if (payload instanceof Map<?, ?> map) {
                result.put("result", map);
            } else {
                result.put("result", Map.of());
            }
            return HandlerResult.ok(result);
        }
        Object code = body.get("code");
        Object error = body.get("error");
        return HandlerResult.fail(code == null ? E2AConstants.CODE_INTERNAL_ERROR : String.valueOf(code),
                error == null ? "heartbeat operation failed" : String.valueOf(error));
    }

    private static void putIfBlank(Map<String, Object> params, String key, String value) {
        Object current = params.get(key);
        if ((current == null || String.valueOf(current).isBlank()) && value != null && !value.isBlank()) {
            params.put(key, value);
        }
    }

    private static HandlerResult scheduledResult(Map<String, Object> body) {
        if (Boolean.TRUE.equals(body.get("ok"))) {
            Object payload = body.get("payload");
            Map<String, Object> result = payload instanceof Map<?, ?> map
                    ? copyStringMap(map) : new LinkedHashMap<>();
            return HandlerResult.ok(result);
        }
        Object code = body.get("code");
        Object error = body.get("error");
        return HandlerResult.fail(code == null ? E2AConstants.CODE_INTERNAL_ERROR : String.valueOf(code),
                error == null ? "request failed" : String.valueOf(error));
    }

    private static Map<String, Object> copyStringMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static boolean isApprovalAnswer(E2ARequestContext request) {
        Object answers = request.params().get("answers");
        if (!(answers instanceof List<?>)) {
            return false;
        }
        String source = text(request.params().get("source"), "");
        return source.isBlank() || source.endsWith("_interrupt");
    }

    private static String queryText(E2ARequestContext request) {
        Object value = request.params().get("query");
        if (value == null) {
            value = request.params().get("content");
        }
        String query = value == null ? "" : String.valueOf(value);
        if (!query.isBlank()) {
            return query;
        }
        // The enterprise HTTP gateway sends an OpenAI-style messages array rather than a query field. Its
        // messages carry the current user turn; stored history is still loaded by this handler, not resent.
        Object messages = request.params().get("messages");
        if (!(messages instanceof List<?> entries)) {
            return query;
        }
        String latest = "";
        for (Object entry : entries) {
            if (entry instanceof Map<?, ?> message && "user".equals(text(message.get("role"), ""))) {
                latest = messageContentText(message.get("content"));
            }
        }
        return latest;
    }

    private static String messageContentText(Object content) {
        if (content instanceof List<?> blocks) {
            List<String> texts = new ArrayList<>();
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> item && "text".equals(text(item.get("type"), ""))) {
                    texts.add(text(item.get("text"), ""));
                }
            }
            return String.join("\n", texts);
        }
        return content == null ? "" : String.valueOf(content);
    }

    private static String channel(E2ARequestContext request) {
        return request.channel() == null || request.channel().isBlank() ? DEFAULT_CHANNEL : request.channel();
    }

    /**
     * Normalizes the {@code mode} of {@code session.create} the way Python resolves the session mode. Only the
     * first segment decides: {@code agent.work.normal} and {@code agent.code.fast} are the three-segment spellings
     * the WebUI sends, and both mean an {@code agent} session whose work mode travels in {@code work_mode}. A mode
     * whose first segment is something else is returned unchanged, so the caller rejects it as not implemented
     * instead of silently turning it into an {@code agent} session (design section 5.14).
     *
     * @param mode the requested mode, already defaulted to {@code agent} when absent
     * @return {@code agent} for every spelling that starts with {@code agent}, otherwise the input unchanged
     */
    private static String normalizedMode(String mode) {
        return mode.startsWith(MODE_AGENT + ".") ? MODE_AGENT : mode;
    }

    private static void sendErrorAndClose(ResponseChannel channel, E2ARequestContext request, String code,
            String message) {
        channel.send(E2AResponse.error(request.requestId(), code, message, request.channel(), 0, request.isStream()));
        channel.close();
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value, ""));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double now() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private static String text(Object value, String fallback) {
        String normalized = value == null ? "" : String.valueOf(value).strip();
        return normalized.isEmpty() ? fallback : normalized;
    }

    // --- workspace -------------------------------------------------------------------------------

    /**
     * Lists the entries of a workspace directory of the request (design 6.4).
     *
     * @param request the request that lists the directory
     * @return the answer of the call
     */
    @Override
    public HandlerResult workspaceTree(E2ARequestContext request) {
        return workspaceCall(request, tenantKey -> workspace.tree(tenantKey,
                request.params().get("relative_path")));
    }

    /**
     * Answers the space the workspace of the request uses (design 6.4).
     *
     * @param request the request that asks for the usage
     * @return the answer of the call
     */
    @Override
    public HandlerResult workspaceUsage(E2ARequestContext request) {
        return workspaceCall(request, tenantKey -> workspace.usage(tenantKey, request.params().get("force_refresh"),
                usageIdentity(request)));
    }

    /**
     * Previews a workspace file of the request (design 6.4).
     *
     * @param request the request that previews the file
     * @return the answer of the call
     */
    @Override
    public HandlerResult workspacePreview(E2ARequestContext request) {
        return workspaceCall(request, tenantKey -> workspace.preview(tenantKey,
                request.params().get("relative_path"), request.params().get("max_bytes")));
    }

    /**
     * Deletes workspace entries of the request (design 6.4).
     *
     * @param request the request that deletes the entries
     * @return the answer of the call
     */
    @Override
    public HandlerResult deleteWorkspaceEntries(E2ARequestContext request) {
        return workspaceCall(request, tenantKey -> workspace.delete(tenantKey,
                request.params().get("relative_paths"), usageIdentity(request)));
    }

    /**
     * Answers a workspace download of the request (design 6.4).
     *
     * @param request the request that downloads the entry
     * @return the answer of the call
     */
    @Override
    public HandlerResult downloadWorkspaceEntry(E2ARequestContext request) {
        return workspaceCall(request, tenantKey -> workspace.download(tenantKey,
                request.params().get("relative_path")));
    }

    /**
     * Runs one workspace call; a business failure answers HTTP 200 with the failure, the gateway's rule.
     *
     * @param request the request that is run
     * @param call the workspace call that is run with the tenant key
     * @return the answer of the call
     */
    private HandlerResult workspaceCall(E2ARequestContext request,
            java.util.function.Function<String, Map<String, Object>> call) {
        if (workspace == null) {
            return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "workspace interface is not available");
        }
        String tenantKey = tenantKeyOf(request);
        try {
            return HandlerResult.ok(call.apply(tenantKey));
        } catch (IllegalArgumentException error) {
            return HandlerResult.fail("BAD_REQUEST", error.getMessage());
        } catch (com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseCapabilityException error) {
            return HandlerResult.fail(error.code(), error.getMessage());
        } catch (RuntimeException error) {
            log.warn("workspace request failed: {}", error.getMessage());
            return HandlerResult.fail(E2AConstants.CODE_AGENT_EXECUTION_ERROR, error.getMessage());
        }
    }

    /**
     * Returns the tenant of the request, or {@code null} when the request has no identity.
     *
     * @param request the request whose tenant is read
     * @return the tenant of the request, or {@code null} when the request has no identity
     */
    private static String tenantKeyOf(E2ARequestContext request) {
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        return identity == null ? null : TenantKey.of(identity.groupId(), identity.botId(), identity.userId());
    }

    /**
     * Returns the identity the usage of the request is reported for, or {@code null} without a tenant.
     *
     * @param request the request whose usage identity is read
     * @return the identity the usage of the request is reported for, or {@code null} without a tenant
     */
    private static EnterpriseWorkspace.Identity usageIdentity(E2ARequestContext request) {
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        return identity == null ? null
                : new EnterpriseWorkspace.Identity(identity.userId(), identity.groupId(), identity.botId());
    }

    // --- agent templates -------------------------------------------------------------------------

    /**
     * Lists the agent templates the request may see (design 6.4, phase three).
     *
     * @param request the request that lists the templates
     * @return the answer of the call
     */
    @Override
    public HandlerResult listAgentTemplates(E2ARequestContext request) {
        return templatesCall(request, tenantKey -> Map.of("templates",
                workspace.agentTemplateList(tenantKey, request.metadata().get("expert_packages"))));
    }

    /**
     * Shows one agent template of the request (design 6.4, phase three).
     *
     * @param request the request that shows the template
     * @return the answer of the call
     */
    @Override
    public HandlerResult showAgentTemplate(E2ARequestContext request) {
        return templatesCall(request, tenantKey -> Map.of("template",
                workspace.agentTemplateShow(tenantKey, request.metadata().get("expert_packages"),
                        templateName(request))));
    }

    /**
     * Lists the files of one agent template of the request (design 6.4, phase three).
     *
     * @param request the request that lists the files
     * @return the answer of the call
     */
    @Override
    public HandlerResult listAgentTemplateFiles(E2ARequestContext request) {
        return templatesCall(request, tenantKey -> Map.of("tree",
                workspace.agentTemplateFiles(tenantKey, request.metadata().get("expert_packages"),
                        templateName(request))));
    }

    /**
     * Reads one file of an agent template of the request (design 6.4, phase three).
     *
     * @param request the request that reads the file
     * @return the answer of the call
     */
    @Override
    public HandlerResult readAgentTemplateFile(E2ARequestContext request) {
        return templatesCall(request, tenantKey -> workspace.agentTemplateFile(tenantKey,
                request.metadata().get("expert_packages"), templateName(request),
                request.params().get("path")));
    }

    /**
     * Installs one agent template from the Hub (design 6.4, phase three).
     *
     * @param request the request that installs the template
     * @return the answer of the call
     */
    @Override
    public HandlerResult installAgentTemplate(E2ARequestContext request) {
        return templatesCall(request, tenantKey -> workspace.agentTemplateInstall(tenantKey,
                request.metadata().get("expert_packages"), templateName(request),
                request.params().get("version")));
    }

    /**
     * Uninstalls one agent template (design 6.4, phase three).
     *
     * @param request the request that uninstalls the template
     * @return the answer of the call
     */
    @Override
    public HandlerResult uninstallAgentTemplate(E2ARequestContext request) {
        return templatesCall(request, tenantKey -> workspace.agentTemplateUninstall(tenantKey,
                request.metadata().get("expert_packages"), templateName(request)));
    }

    /**
     * The package name of an agent template request: the id parameter wins over name, as in Python.
     *
     * @param request the request that names the template
     * @return the package name of an agent template request
     */
    private static Object templateName(E2ARequestContext request) {
        Object id = request.params().get("id");
        return id != null && !String.valueOf(id).isEmpty() ? id : request.params().get("name");
    }

    /**
     * Runs one agent template call; a business failure answers HTTP 200 with the failure.
     *
     * @param request the request that is run
     * @param call the agent template call that is run with the package name
     * @return the answer of the call
     */
    private HandlerResult templatesCall(E2ARequestContext request,
            java.util.function.Function<String, Map<String, Object>> call) {
        if (workspace == null) {
            return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "workspace interface is not available");
        }
        try {
            return HandlerResult.ok(call.apply(tenantKeyOf(request)));
        } catch (IllegalArgumentException error) {
            return HandlerResult.fail("BAD_REQUEST", error.getMessage());
        } catch (EnterpriseCapabilityException error) {
            return HandlerResult.fail(error.code(), error.getMessage());
        } catch (RuntimeException error) {
            log.warn("agent template request failed: {}", error.getMessage());
            return HandlerResult.fail(E2AConstants.CODE_AGENT_EXECUTION_ERROR, error.getMessage());
        }
    }

    /**
     * The storage of one request: a session store and, when wired, a project registry built on the paths the
     * request's identity resolves to (design D11, section 5.15). Built fresh per request and dropped after it,
     * so the process never holds a directory handle across requests (invariant I16).
     *
     * @param sessions session storage rooted at the request's directory
     * @param projects project registry rooted at the request's directory, null when not wired
     * @param agentRoot the agent root of the request: the data root of the personal edition, the tenant root
     *                  of the enterprise edition
     */
    private record RequestStores(SessionStore sessions, ProjectStore projects, Path agentRoot) {
        /**
         * Returns a project handler over this request's registry and session storage, {@code null} without a registry.
         *
         * @return a project handler over this request's registry and session storage, {@code null} without a registry
         */
        ProjectRequestHandler projectHandler() {
            return projects == null ? null
                    : new ProjectRequestHandler(projects, sessions, agentRoot);
        }
    }

    /**
     * The model one chat turn runs on.
     *
     * @param profile the model the turn is bound to
     * @param metadata the session whose model is the fallback name
     * @param requestTimeout the timeout of the model template the model came from, {@code null} for a model of
     *                       config.yaml, which keeps the agent's default request time
     */
    private record ModelSelection(ModelProfile profile, SessionMetadata metadata, Duration requestTimeout) {
    }

    /**
     * A turn that waits for the user's answer to an approval question.
     *
     * <p>It is removed when an answer arrives, before the resumed turn connects its servers. An answer is therefore
     * used up even when a server cannot be connected: that turn fails, the tool call is lost and the user has to ask
     * again.
     *
     * @param interaction the question
     * @param mcpNames MCP servers the turn started with; the resumed turn needs the same ones, because the tool that
     *                 waits for the approval may belong to one of them
     */
    private record PausedTurn(PendingInteraction interaction, List<String> mcpNames) {
    }

    /**
     * What one chat message asks for.
     *
     * @param userText the text the user typed, blank only for a resumed turn
     * @param chosen the equipment, skills and scene the message selects
     * @param resumed the paused turn the message answers, empty for a new turn
     * @param canAskForApproval whether the turn may pause and wait for an approval
     */
    private record TurnInput(String userText, ChatExtensionParams chosen, Optional<PausedTurn> resumed,
            boolean canAskForApproval) {
        private boolean isResume() {
            return resumed.isPresent();
        }

        private List<String> mcpNames() {
            return resumed.map(PausedTurn::mcpNames).orElseGet(chosen::mcpNames);
        }
    }

    /**
     * One chat turn whose session and model are known.
     *
     * @param request the chat request
     * @param channel receives the frames
     * @param stores the storage of the request
     * @param selection the model of the turn and the session it runs in
     * @param input what the message asks for
     */
    private record ChatTurn(E2ARequestContext request, ResponseChannel channel, RequestStores stores,
            ModelSelection selection, TurnInput input) {
        private SessionStore store() {
            return stores.sessions();
        }

        private SessionMetadata metadata() {
            return selection.metadata();
        }

        private String sessionId() {
            return metadata().sessionId();
        }
    }
}
