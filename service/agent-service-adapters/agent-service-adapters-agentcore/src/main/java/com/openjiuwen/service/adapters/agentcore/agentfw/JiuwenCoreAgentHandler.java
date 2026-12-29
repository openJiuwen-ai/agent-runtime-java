/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.agentfw;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.common.schema.BaseCard;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.controller.schema.ControllerOutput;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.base.Tag;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerConfig;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.step.PauseRequestRegistry;
import com.openjiuwen.core.session.checkpointer.step.StepCheckpointRecoveryService;
import com.openjiuwen.core.session.checkpointer.step.StepCursor;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.singleagent.ControllerAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.deep_agent.SessionBusyException;
import com.openjiuwen.harness.tools.CheckpointerRedisTodoStorageProvider;
import com.openjiuwen.harness.tools.multimodal.ImageMimeSniffer;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Default {@link AgentHandler} for OpenJiuwen agent-core-java, delegating to
 * {@code Runner}.
 *
 * @since 0.1.0
 */
public class JiuwenCoreAgentHandler implements AgentHandler {
    private static final Logger log = LoggerFactory.getLogger(JiuwenCoreAgentHandler.class);

    private static final AtomicBoolean RUNNER_STARTED = new AtomicBoolean(false);

    /** agent-core-java OutputSchema type name for tool-call interrupts. */
    private static final String INTERACTION_TYPE = "__interaction__";

    private static final String INPUT_QUERY = "query";

    private static final String INPUT_CONVERSATION_ID = "conversation_id";

    private static final String INPUT_MESSAGES = "messages";

    /**
     * Existing core passthrough key (copied into callback-extra by ReActAgent): carries the
     * original non-text request parts so delegation rails can resolve raw attachment refs
     * without core changes.
     */
    private static final String INPUT_RUN_CONTEXT = "run_context";

    /** Key inside run_context holding the original non-text parts. */
    private static final String RUN_CONTEXT_REQUEST_PARTS = "request_parts";

    private static final String INPUT_USER_ID = "user_id";

    private static final String INPUT_SPACE_ID = "space_id";

    private static final String INPUT_TENANT_ID = "tenant_id";

    private static final String REMOTE_TOOL_RESULTS = "runtime.remoteToolResults";

    private static final String DEFAULT_AGENT_SESSION_ID = "default_session";

    private static final String SYNTHETIC_AGENT_ID_PREFIX = "service-agentcore:";

    /**
     * Placeholder query driving the continuation invoke of an explicitly
     * resumed session: the checkpointed state carries the task context, so
     * the query only needs to satisfy the non-empty-input contract.
     */
    private static final String RESUME_QUERY = "[resume]";

    private static final List<String> INVOKE_CONTENT_KEYS = List.of("output", "content", "response", "result", "data",
            "payload");

    private static final List<String> STREAM_CONTENT_KEYS = List.of("content", "delta", "output", "response", "result",
            "data", "payload");

    private static final List<String> ERROR_CONTENT_KEYS = List.of("error", "message");

    private static final long DEFAULT_STREAM_DRAIN_TIMEOUT_MS = 30_000L;

    private static final long DEFAULT_PENDING_RELEASE_RETRY_DELAY_MS = 60_000L;

    private static final long DEFAULT_SESSION_RELEASE_WAIT_TIMEOUT_MS = 30_000L;

    private static final ThreadPoolExecutor STREAM_DRAIN_EXECUTOR = createStreamDrainExecutor();

    private static final ThreadPoolExecutor PENDING_RELEASE_EXECUTOR = createPendingReleaseExecutor();

    private final Object agent;

    private final MiddlewareAdapterRegistrar middlewareAdapterRegistrar;

    private final ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar;

    private volatile boolean isHostedRuntime;

    private boolean hasStarted;

    private final LlmModelCatalog modelCatalog;

    private final String instanceScope;

    private volatile boolean isModelsRegistered;

    /** Tracks in-flight handler calls per session so a runtime release waits for the last one. */
    private final ConcurrentHashMap<String, AtomicInteger> activeSessionRequests = new ConcurrentHashMap<>();

    /** Release-in-progress markers so new requests for the same session wait outside map locks. */
    private final ConcurrentHashMap<String, Object> releasingSessions = new ConcurrentHashMap<>();

    /**
     * Sessions whose background stream ended abnormally before a safe release point. They are
     * skipped by automatic releases during a bounded grace period, then released by a delayed
     * retry; explicit {@link #clearSession(String)} clears them immediately.
     */
    private final Set<String> pendingReleaseSessions = ConcurrentHashMap.newKeySet();

    /**
     * Creates a handler with the given agent and default middleware/external registrars.
     *
     * @param agent the agent instance or agent-id string
     */
    public JiuwenCoreAgentHandler(Object agent) {
        this(agent, null, null);
    }

    /**
     * Creates a handler with middleware registration support.
     *
     * @param agent the agent instance or agent-id string
     * @param middlewareAdapterRegistrar the middleware adapter registrar
     */
    public JiuwenCoreAgentHandler(Object agent, MiddlewareAdapterRegistrar middlewareAdapterRegistrar) {
        this(agent, middlewareAdapterRegistrar, null);
    }

    /**
     * Creates a handler with external service registration support.
     *
     * @param agent the agent instance or agent-id string
     * @param externalSvcAdapterRegistrar the external service adapter registrar
     */
    public JiuwenCoreAgentHandler(Object agent, ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar) {
        this(agent, null, externalSvcAdapterRegistrar);
    }

    /**
     * Creates a handler with middleware and external service registrars.
     *
     * @param agent the agent instance or agent-id string
     * @param middlewareAdapterRegistrar the middleware adapter registrar
     * @param externalSvcAdapterRegistrar the external service adapter registrar
     */
    public JiuwenCoreAgentHandler(Object agent, MiddlewareAdapterRegistrar middlewareAdapterRegistrar,
            ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar) {
        this(agent, middlewareAdapterRegistrar, externalSvcAdapterRegistrar, null, null);
    }

    /**
     * Creates a catalog-aware handler while preserving existing registrar ownership.
     *
     * @param agent the agent instance or agent-id string
     * @param middlewareAdapterRegistrar middleware adapter registrar, if available
     * @param externalSvcAdapterRegistrar external service adapter registrar, if available
     * @param instanceScope unique deployment instance scope when a catalog is provided
     * @param modelCatalog deployment model catalog, or null to disable selection
     * @throws IllegalArgumentException if a catalog has no instance scope
     */
    public JiuwenCoreAgentHandler(Object agent, MiddlewareAdapterRegistrar middlewareAdapterRegistrar,
            ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar, String instanceScope,
            LlmModelCatalog modelCatalog) {
        if (modelCatalog != null && (instanceScope == null || instanceScope.isBlank())) {
            throw new IllegalArgumentException("A model catalog requires a unique instance scope");
        }
        this.agent = agent;
        this.middlewareAdapterRegistrar = middlewareAdapterRegistrar;
        this.externalSvcAdapterRegistrar = externalSvcAdapterRegistrar;
        this.instanceScope = instanceScope;
        this.modelCatalog = modelCatalog;
    }

    /**
     * Returns the wrapped agent instance.
     *
     * <p>This is a read-only extension hook for runtime integrations that decorate the default
     * handler while preserving the application-provided agent instance.
     *
     * @return the agent delegate
     */
    public Object getAgent() {
        return agent;
    }

    /**
     * Indicates that process resources are managed externally by hosted lifecycle.
     * Subclasses still own their local enhancement installation and removal.
     *
     * @return whether this handler is bound to hosted runtime ownership
     */
    protected final boolean isHostedRuntime() {
        return isHostedRuntime;
    }

    synchronized void validateHostedRunner(MiddlewareAdapterRegistrar sharedMiddleware,
            ExternalSvcAdapterRegistrar sharedExternal) {
        if (hasStarted || isHostedRuntime) {
            throw new IllegalStateException("Core handler already started or bound to a hosted runtime");
        }
        if (middlewareAdapterRegistrar != null && middlewareAdapterRegistrar != sharedMiddleware) {
            throw new IllegalStateException("Hosted Core handler has a different middleware registrar");
        }
        if (externalSvcAdapterRegistrar != null && externalSvcAdapterRegistrar != sharedExternal) {
            throw new IllegalStateException("Hosted Core handler has a different external registrar");
        }
    }

    synchronized void bindHostedRunner(MiddlewareAdapterRegistrar sharedMiddleware,
            ExternalSvcAdapterRegistrar sharedExternal) {
        validateHostedRunner(sharedMiddleware, sharedExternal);
        isHostedRuntime = true;
    }

    /**
     * Executes the agent in streaming mode, producing an iterator of output chunks.
     *
     * <p>Subclasses may override to swap the agent instance used for a single task,
     * enabling per-task agent isolation.
     *
     * @param inputs the runner inputs
     * @param session the runner session
     * @param streamModes the requested stream modes
     * @return the output iterator
     */
    protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
            List<StreamMode> streamModes) {
        prepareAgentForExecution(agent);
        return Runner.runAgentStreaming(agent, inputs, session, null, streamModes);
    }

    /**
     * Executes the agent synchronously, returning the raw result.
     *
     * <p>Subclasses may override to swap the agent instance used for a single task,
     * enabling per-task agent isolation.
     *
     * @param inputs the runner inputs
     * @param session the runner session
     * @return the raw agent result
     */
    protected Object executeAgent(Map<String, Object> inputs, Object session) {
        prepareAgentForExecution(agent);
        return Runner.runAgent(agent, inputs, session, null);
    }

    /**
     * Applies Runtime's Redis default before a DeepAgent initializes its Todo tools.
     * Subclasses executing per-task instances must call this on the actual instance.
     * Existing initialized agents and explicit storage choices remain untouched.
     *
     * @param executionAgent the actual agent instance or identifier to execute
     */
    protected final void prepareAgentForExecution(Object executionAgent) {
        if (!(executionAgent instanceof DeepAgent deepAgent) || deepAgent.isInitialized()) {
            return;
        }
        var config = deepAgent.getConfig();
        if (config.isTodoStorageTypeExplicit() || deepAgent.getKvStore() != null
                || config.getKvStoreConfig() != null && !config.getKvStoreConfig().isEmpty()) {
            return;
        }
        // Both the auto-configuration and an explicitly supplied registrar publish here.
        CheckpointerConfig checkpointer = RunnerConfig.getRunnerConfig().getCheckpointerConfig();
        if (checkpointer != null && ("redis".equals(checkpointer.getType())
                || "redis_checkpointer_cluster".equals(checkpointer.getType()))) {
            config.setTodoStorageType(CheckpointerRedisTodoStorageProvider.TYPE);
        }
    }

    @Override
    public synchronized void start() {
        hasStarted = true;
        if (isHostedRuntime) {
            registerModels();
            return;
        }
        if (!RUNNER_STARTED.compareAndSet(false, true)) {
            registerModels();
            return;
        }
        log.info("Starting AgentCore Runner");
        boolean isStartupComplete = false;
        try {
            startRunner();
            try {
                registerModels();
            } catch (RuntimeException | Error failure) {
                try {
                    Runner.stop();
                } catch (RuntimeException | Error cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
            isStartupComplete = true;
        } finally {
            if (!isStartupComplete) {
                RUNNER_STARTED.set(false);
            }
        }
    }

    private void startRunner() {
        // Assemble the runner config from a runtime-owned base instead of
        // mutating the process-global config slot: the middleware registrar
        // writes the checkpointer settings into the local copy, and the
        // explicit Runner.setConfig installs it through the documented
        // setConfig-then-start contract. This must happen before anything
        // touches the Runner class — registerToRunner() reaches
        // Runner.resourceMgr() and Runner.start() reads the global config —
        // so the installed config can no longer be lost to Runner class
        // initialization ordering on cores that still overwrite the global
        // config in their static initializer.
        RunnerConfig config = RunnerConfig.DEFAULT_RUNNER_CONFIG.copy();
        if (middlewareAdapterRegistrar != null) {
            middlewareAdapterRegistrar.applyToRunnerConfig(config);
        }
        Runner.setConfig(config);
        if (externalSvcAdapterRegistrar != null) {
            externalSvcAdapterRegistrar.registerToRunner();
        }
        var start = Runner.start();
        if (start != null) {
            start.toCompletableFuture().join();
        }
    }

    private void registerModels() {
        if (modelCatalog == null || isModelsRegistered) {
            return;
        }
        List<String> added = new ArrayList<>();
        try {
            registerCatalogModels(added);
            isModelsRegistered = true;
        } catch (RuntimeException | Error failure) {
            rollbackModels(added, failure);
            throw failure;
        }
    }

    private void registerCatalogModels(List<String> added) {
        for (var entry : modelCatalog.models().entrySet()) {
            Model model = createCatalogModel(entry.getValue());
            String id = coreModelId(entry.getKey());
            var result = Runner.resourceMgr().addModel(id, () -> model, List.of(Tag.GLOBAL));
            if (result == null || !result.isOk()) {
                throw registrationDiagnostic("registration", id, result == null ? null : result.getError());
            }
            added.add(id);
            if (Runner.resourceMgr().getModel(id).toCompletableFuture().join() != model) {
                throw new IllegalStateException("Runtime model registration verification failed");
            }
        }
    }

    private static void rollbackModels(List<String> added, Throwable failure) {
        for (String id : added) {
            try {
                Runner.resourceMgr().removeModelForce(id, true);
            } catch (RuntimeException | Error rollbackFailure) {
                IllegalStateException diagnostic = registrationDiagnostic("rollback", id, rollbackFailure);
                log.error("{}", diagnostic.getMessage());
                failure.addSuppressed(diagnostic);
            }
        }
    }

    /**
     * Builds a Core model using deployment connection fields and shared generation settings.
     *
     * @param definition deployment model connection fields
     * @return configured Core model
     */
    private Model createCatalogModel(LlmModelCatalog.ModelDefinition definition) {
        ModelClientConfig client = ModelClientConfig.builder()
                .clientProvider(definition.provider()).apiKey(definition.apiKey())
                .apiBase(definition.apiBase()).verifySsl(definition.sslVerify())
                .timeout(modelCatalog.timeout().getSeconds()
                        + modelCatalog.timeout().getNano() / 1_000_000_000.0).build();
        ModelRequestConfig generation = ModelRequestConfig.builder()
                .modelName(definition.modelName()).temperature(modelCatalog.temperature())
                .topP(modelCatalog.topP()).build();
        return new Model(client, generation);
    }

    /**
     * Keeps diagnostic type, Core code and stack location without credential-bearing exception messages.
     *
     * @param operation failed registration or rollback operation
     * @param id namespaced model identifier
     * @param error underlying error with potentially sensitive details
     * @return sanitized failure diagnostic
     */
    private static IllegalStateException registrationDiagnostic(String operation, String id, Object error) {
        String reason = error == null ? "missing error details" : error.getClass().getName();
        if (error instanceof BaseError coreError) {
            reason += " (status=" + coreError.getStatus() + ", code=" + coreError.getCode() + ")";
        }
        IllegalStateException diagnostic = new IllegalStateException(
                "Runtime model " + operation + " failed: id=" + id + ", reason=" + reason);
        if (error instanceof Throwable throwable) {
            diagnostic.setStackTrace(throwable.getStackTrace());
        }
        return diagnostic;
    }

    private String coreModelId(String publicId) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return "runtime:model:" + encoder.encodeToString(instanceScope.getBytes(StandardCharsets.UTF_8))
                + ":" + encoder.encodeToString(publicId.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Adds the validated selection after all normal and tool-resume input construction.
     *
     * @param request normalized request
     * @return Core inputs with the validated selection
     * @throws IllegalArgumentException if selection is disabled or the alias is unknown
     * @throws IllegalStateException if the catalog has not been registered
     */
    private Map<String, Object> buildExecutionInputs(ServeRequest request) {
        String selected = request.getModelName();
        if (modelCatalog == null) {
            if (selected != null) {
                throw new IllegalArgumentException("Request model selection is not enabled for this handler");
            }
            return buildInputs(request);
        }
        String publicId = selected == null ? modelCatalog.defaultId() : selected;
        if (!modelCatalog.models().containsKey(publicId)) {
            throw new IllegalArgumentException("Unknown model_name for this agent instance");
        }
        if (!isModelsRegistered) {
            throw new IllegalStateException("Runtime model catalog has not been registered; start the handler first");
        }
        Map<String, Object> inputs = buildInputs(request);
        inputs.put("model_id", coreModelId(publicId));
        return inputs;
    }

    @Override
    public void stop() {
        if (isHostedRuntime) {
            return;
        }
        isModelsRegistered = false;
        if (!RUNNER_STARTED.get()) {
            return;
        }
        log.info("Stopping AgentCore Runner");
        try {
            Runner.stop();
        } catch (Exception ex) {
            log.error("Failed to stop AgentCore Runner", ex);
            throw ex;
        } finally {
            RUNNER_STARTED.set(false);
        }
    }

    static boolean isRunnerStarted() {
        return RUNNER_STARTED.get();
    }

    /**
     * Resets the runner-started flag so a subsequent {@link #start()} re-applies registrar config.
     */
    public static void resetRunnerStarted() {
        RUNNER_STARTED.set(false);
    }

    @Override
    public void clearSession(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        log.info("Releasing AgentCore session for conversation_id={}", conversationId);
        PauseRequestRegistry.clearPauseRequest(conversationId);
        Runner.release(conversationId).toCompletableFuture().join();
        contextEngine(executionAgent()).ifPresent(engine -> engine.clearContext(null, conversationId));
        pendingReleaseSessions.remove(conversationId);
    }

    /**
     * Marks one handler call as in flight for the session so a concurrent call cannot have its
     * pooled runtime state cleared by another call's completion.
     *
     * @param sessionId resolved session identifier
     */
    private void beginSessionRequest(String sessionId) {
        if (sessionId == null) {
            return;
        }
        activeSessionRequests.compute(sessionId, (key, count) -> {
            if (count == null) {
                return new AtomicInteger(1);
            }
            count.incrementAndGet();
            return count;
        });
        try {
            awaitSessionRelease(sessionId);
        } catch (InterruptedException ex) {
            Thread.interrupted();
            endSessionRequest(sessionId, false);
            log.warn("Interrupted while waiting for AgentCore session release: session_id={}", sessionId, ex);
            throw new IllegalStateException(
                    "Interrupted while waiting for session release: session_id=" + sessionId, ex);
        } catch (IllegalStateException ex) {
            endSessionRequest(sessionId, false);
            throw ex;
        }
    }

    private void awaitSessionRelease(String sessionId) throws InterruptedException {
        Object marker = releasingSessions.get(sessionId);
        if (marker == null) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sessionReleaseWaitTimeoutMs());
        synchronized (marker) {
            while (releasingSessions.get(sessionId) == marker) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) {
                    log.warn("Timed out waiting for AgentCore session release: session_id={}", sessionId);
                    throw new IllegalStateException(
                            "Timed out waiting for AgentCore session release: session_id=" + sessionId);
                }
                TimeUnit.NANOSECONDS.timedWait(marker, remainingNanos);
            }
        }
    }

    /**
     * Returns the maximum time a new request waits for an in-progress runtime release of the same
     * session.
     *
     * @return session release wait timeout in milliseconds
     */
    protected long sessionReleaseWaitTimeoutMs() {
        return DEFAULT_SESSION_RELEASE_WAIT_TIMEOUT_MS;
    }

    /**
     * Releases the request-scoped session runtime once the last in-flight handler call for the
     * session completes, without touching the checkpointer store so multi-turn sessions stay
     * resumable.
     *
     * @param sessionId resolved session identifier
     * @param shouldReleaseRuntime whether the caller consumed the request to a safe release point
     */
    private void endSessionRequest(String sessionId, boolean shouldReleaseRuntime) {
        if (sessionId == null) {
            return;
        }
        AtomicReference<Object> releaseMarker = new AtomicReference<>();
        activeSessionRequests.computeIfPresent(sessionId, (key, count) -> {
            if (count.decrementAndGet() > 0) {
                return count;
            }
            if (shouldReleaseRuntime && !pendingReleaseSessions.contains(key)) {
                Object marker = new Object();
                if (releasingSessions.putIfAbsent(key, marker) == null) {
                    releaseMarker.set(marker);
                }
            }
            return null;
        });
        Object marker = releaseMarker.get();
        if (marker != null) {
            releaseSessionRuntimeWithMarker(sessionId, marker);
        }
    }

    private void releaseSessionRuntimeWithMarker(String sessionId, Object marker) {
        try {
            releaseSessionRuntime(sessionId);
        } finally {
            releasingSessions.remove(sessionId, marker);
            synchronized (marker) {
                marker.notifyAll();
            }
        }
    }

    private void markPendingRelease(String sessionId) {
        if (sessionId == null || !pendingReleaseSessions.add(sessionId)) {
            return;
        }
        log.warn("AgentCore session marked pending release after abnormal stream termination: session_id={}",
                sessionId);
        long retryDelayMs = pendingReleaseRetryDelayMs();
        CompletableFuture.delayedExecutor(retryDelayMs, TimeUnit.MILLISECONDS, PENDING_RELEASE_EXECUTOR)
                .execute(() -> releasePendingSession(sessionId));
    }

    private void releasePendingSession(String sessionId) {
        pendingReleaseSessions.remove(sessionId);
        AtomicReference<Object> releaseMarker = new AtomicReference<>();
        activeSessionRequests.compute(sessionId, (key, count) -> {
            if (count != null && count.get() > 0) {
                return count;
            }
            Object marker = new Object();
            if (releasingSessions.putIfAbsent(key, marker) == null) {
                releaseMarker.set(marker);
            }
            return null;
        });
        Object marker = releaseMarker.get();
        if (marker != null) {
            releaseSessionRuntimeWithMarker(sessionId, marker);
        }
    }

    /**
     * Returns the grace period before a session marked pending is released automatically.
     *
     * @return pending release retry delay in milliseconds
     */
    protected long pendingReleaseRetryDelayMs() {
        return DEFAULT_PENDING_RELEASE_RETRY_DELAY_MS;
    }

    /**
     * Releases the request-scoped session runtime once the last in-flight handler call for the
     * session completes, without touching the checkpointer store so multi-turn sessions stay
     * resumable.
     *
     * @param sessionId resolved session identifier
     */
    private void endSessionRequest(String sessionId) {
        endSessionRequest(sessionId, true);
    }

    /**
     * Drops the in-memory per-session runtime state retained by ReActAgent's context engine and
     * affinity window after a request completes. Checkpointed conversation state is preserved.
     *
     * <p>Other agent implementations keep their legacy in-memory conversation state because they
     * do not persist it through the checkpointer; clearing it on every request would lose history.
     * Legacy {@code BaseAgent}/{@code ControllerAgent} implementations continue to be cleared
     * only through explicit {@link #clearSession(String)}.</p>
     *
     * @param sessionId resolved session identifier
     */
    private void releaseSessionRuntime(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        FutureTask<Void> releaseTask = new FutureTask<>(() -> {
            Object resolved = executionAgent();
            Object releaseTarget = resolved instanceof DeepAgent deepAgent ? deepAgent.reactAgent() : resolved;
            if (releaseTarget instanceof ReActAgent reactAgent) {
                reactAgent.releaseSessionRuntime(sessionId);
            }
            return null;
        });
        releaseTask.run();
        try {
            releaseTask.get();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            log.warn("Failed to release AgentCore session runtime for session_id={}", sessionId, cause);
        } catch (InterruptedException ex) {
            Thread.interrupted();
            log.warn("Interrupted while releasing AgentCore session runtime for session_id={}", sessionId, ex);
        }
    }

    /**
     * This handler implements the issue #117 session operations
     * ({@link #resumeSession(String)}, {@link #requestPause(String, Map)},
     * {@link #compactSession(String, Map)} have real implementations), so
     * the capability probe returns {@code true} and callers may rely on the
     * operations instead of rejecting them.
     *
     * @return {@code true}, always
     */
    @Override
    public boolean supportsSessionOperations() {
        return true;
    }

    /**
     * Resumes a user-paused session from the persisted paused boundary
     * (issue #117): the paused step cursor is flipped back to RUNNING and
     * the execution continues from that boundary on the same session id, so
     * the context and business state restored from the checkpoint keep every
     * completed round and no round is replayed. The continuation runs
     * synchronously and its result is audited; a missing paused cursor or an
     * unsupported checkpoint backend surfaces as {@link IllegalStateException}.
     *
     * <p>When the continuation fails before reaching the first step
     * boundary, the persisted paused evidence is restored so the session
     * stays resumable; a continuation that already advanced past a boundary
     * leaves its snapshots in place, because such a session holds a real
     * mid-flight state a fresh resume must not rewind.</p>
     *
     * @param sessionId session id of the paused session
     * @throws IllegalStateException when no paused cursor exists for the
     *         session or the explicit resume was rejected
     */
    @Override
    public void resumeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalStateException("Cannot resume a blank session id");
        }
        beginSessionRequest(sessionId);
        try {
            StepCheckpointRecoveryService recovery = new StepCheckpointRecoveryService(
                    CheckpointerFactory.getCheckpointer(), null);
            StepCheckpointRecoveryService.RecoveryAction action = recovery.resumePaused(sessionId);
            if (action.type() != StepCheckpointRecoveryService.RecoveryActionType.RESUMED_EXPLICITLY) {
                throw new IllegalStateException("Resume rejected for session_id " + sessionId + ": "
                        + action.detail());
            }
            log.info("Paused session resumed from boundary {}: session_id={}, seq={}",
                    action.cursor(), sessionId, action.cursor() == null ? null : action.cursor().getSeq());
            FutureTask<Void> continuation = new FutureTask<>(() -> {
                continueFromBoundary(sessionId);
                return null;
            });
            continuation.run();
            try {
                continuation.get();
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                restorePausedEvidenceAfterFailure(cause, sessionId);
                rethrowContinuationFailure(cause, sessionId);
            } catch (InterruptedException ex) {
                Thread.interrupted();
                restorePausedEvidenceAfterFailure(ex, sessionId);
                throw new IllegalStateException(
                        "Resume continuation was interrupted for session_id " + sessionId, ex);
            }
        } finally {
            endSessionRequest(sessionId);
        }
    }

    private void restorePausedEvidenceAfterFailure(Throwable failure, String sessionId) {
        if (!restorePausedEvidence(sessionId)) {
            failure.addSuppressed(new IllegalStateException(
                    "Paused evidence not restored for session_id " + sessionId
                            + "; the continuation already advanced past a step boundary"));
        }
    }

    private static void rethrowContinuationFailure(Throwable cause, String sessionId) {
        if (cause instanceof Error error) {
            throw error;
        }
        if (cause instanceof BaseError baseError) {
            throw baseError;
        }
        if (cause instanceof AgentExecutionException executionFailure) {
            throw executionFailure;
        }
        if (cause instanceof IllegalStateException stateFailure) {
            throw stateFailure;
        }
        if (cause instanceof IllegalArgumentException argumentFailure) {
            throw argumentFailure;
        }
        if (cause instanceof UnsupportedOperationException unsupportedFailure) {
            throw unsupportedFailure;
        }
        if (cause instanceof NullPointerException nullFailure) {
            throw nullFailure;
        }
        if (cause instanceof ClassCastException castFailure) {
            throw castFailure;
        }
        if (cause instanceof CompletionException completionFailure) {
            throw completionFailure;
        }
        if (cause instanceof ConcurrentModificationException concurrentFailure) {
            throw concurrentFailure;
        }
        if (cause instanceof SecurityException securityFailure) {
            throw securityFailure;
        }
        throw new IllegalStateException("Resume continuation failed for session_id " + sessionId, cause);
    }

    /**
     * Restores the persisted paused evidence of a session whose resume
     * continuation failed: a request-scoped session recovers the persisted
     * snapshot (the resume flipped it to RUNNING), the original paused
     * cursor is written back onto that live state, and the regular save
     * transaction republishes it. A backend that has no paused cursor
     * anymore (the continuation already saved a newer boundary) is skipped,
     * so a genuinely mid-flight session is never rewound to its pause point.
     *
     * @param sessionId session id whose paused evidence is restored
     * @return true when the paused evidence was persisted again
     */
    private boolean restorePausedEvidence(String sessionId) {
        Checkpointer checkpointer = CheckpointerFactory.getCheckpointer();
        StepCheckpointRecoveryService recovery = new StepCheckpointRecoveryService(checkpointer, null);
        StepCursor paused = recovery.pausedCursor(sessionId);
        if (paused == null) {
            return false;
        }
        try {
            AgentSessionApi session = AgentSession.createAgentSession(sessionId, Map.of(), resolveSessionCard());
            session.preRun(Map.of());
            Map<String, Object> pausedMap = new LinkedHashMap<>();
            pausedMap.put(StepCursor.PAUSED_STATE_KEY, paused.toMap());
            // The paused evidence lives in the agent-state partition (the
            // partition the checkpointer reads cursors from), so the write
            // goes through the session's agent-state collection rather than
            // the facade's global-state updater.
            if (session instanceof AgentSession agentSession) {
                agentSession.getInner().state().update(pausedMap);
            } else {
                session.updateState(pausedMap);
            }
            session.commit();
            log.info("Paused evidence restored after failed resume: session_id={}, seq={}", sessionId,
                    paused.getSeq());
            return true;
        } catch (RuntimeException restoreFailure) {
            log.warn("Paused evidence restore failed for session_id={}: {}", sessionId,
                    restoreFailure.getMessage());
            return false;
        } finally {
            LoggingUtils.setSessionId();
        }
    }

    /**
     * Continues the paused task on the same session id: a placeholder query
     * drives a fresh invoke that restores the checkpointed state through the
     * regular pre-run path, so the ReAct/Deep task loops resume after the
     * persisted boundary.
     *
     * @param sessionId session id carrying the restored state
     */
    protected void continueFromBoundary(String sessionId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(sessionId);
        request.setMessages(List.of(Map.of("role", "user", "content", RESUME_QUERY)));
        request.setStream(false);
        executeAgent(buildExecutionInputs(request), runnerSession(request));
    }

    /**
     * Publishes the user pause intent to the core step-checkpoint layer
     * (issue #117): the executing agent loop consumes the intent at its next
     * step boundary, persists the PAUSED cursor there, and stops. The intent
     * registry is process-local and mirrors the cancel-flag pattern.
     *
     * <p>The intent registry keys carry the calling thread's tenant context.
     * This method runs on the session-operations pool whose threads hold no
     * tenant binding, while the executing loop consumes intents under the
     * tenant context the Runner resolves for the session - so the caller's
     * tenant id travels inside the pause metadata and is bound to the
     * publishing thread for the duration of the write, keeping both sides on
     * the same tenant-scoped key.</p>
     *
     * @param sessionId session id of the running session
     * @param pauseInfo pause metadata persisted with the paused cursor; may
     *        carry {@code tenant_id} identifying the calling tenant
     */
    @Override
    public void requestPause(String sessionId, Map<String, Object> pauseInfo) {
        if (sessionId == null || sessionId.isBlank()) {
            log.warn("requestPause ignored: blank session id");
            return;
        }
        TenantContext tenantCtx = extractPauseTenantContext(pauseInfo);
        TenantContext previous = TenantContextHolder.getCurrentTenant();
        boolean isBound = tenantCtx != null;
        if (isBound) {
            TenantContextHolder.setCurrentTenant(tenantCtx);
        }
        try {
            boolean isNewIntent = PauseRequestRegistry.requestPause(sessionId, pauseInfo);
            log.info("Pause intent {} for session_id={}", isNewIntent ? "published" : "merged (already pending)",
                    sessionId);
        } finally {
            if (isBound) {
                restorePreviousTenant(previous);
            }
        }
    }

    /**
     * Extracts the tenant context carried by the pause metadata, null when
     * the caller provided no usable tenant id.
     *
     * @param pauseInfo pause metadata published by the coordination layer
     * @return the tenant context, or null when tenant-less
     */
    private static TenantContext extractPauseTenantContext(Map<String, Object> pauseInfo) {
        if (pauseInfo == null) {
            return null;
        }
        Object tenantId = pauseInfo.get("tenant_id");
        if (tenantId instanceof String id && !id.isBlank()) {
            return TenantContext.builder().tenantId(id).build();
        }
        return null;
    }

    /**
     * Restores the publishing thread's previous tenant binding after a
     * tenant-scoped publication, clearing instead when none existed: pooled
     * threads are reused and a leaked binding would contaminate unrelated
     * work.
     *
     * @param previous the tenant context held before the scoped binding
     */
    private static void restorePreviousTenant(TenantContext previous) {
        if (previous != null) {
            TenantContextHolder.setCurrentTenant(previous);
        } else {
            TenantContextHolder.clearCurrentTenant();
        }
    }

    /**
     * Compacts the persisted context of an idle session (issue #117): the
     * session state is restored from the checkpoint through the regular
     * pre-run path, the core compression processors run against the live
     * context, and the compacted state is persisted back through the same
     * checkpoint save path, so the next invocation continues from the
     * compacted context without replaying anything.
     *
     * <p>The compaction result follows the core active-compression contract:
     * {@code compressed} when the context shrank, {@code noop} when nothing
     * changed, and the checkpoint save still runs so the session snapshot
     * stays consistent.</p>
     *
     * @param sessionId session id of the idle session
     * @param options compression options ({@code context_id}, {@code
     *                processor_types}, compression thresholds); may be null
     *                for the default strategy
     * @return a result map with {@code result} and {@code session_id}, never
     *         null
     * @throws IllegalStateException when the session context cannot be located
     *         or the compression execution fails
     */
    @Override
    public Map<String, Object> compactSession(String sessionId, Map<String, Object> options) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalStateException("Cannot compact a blank session id");
        }
        beginSessionRequest(sessionId);
        try {
            Map<String, Object> effectiveOptions = options == null ? Map.of() : options;
            Map<String, Object> kwargs = new LinkedHashMap<>(effectiveOptions);
            kwargs.remove("context_id");
            kwargs.remove("processor_types");
            kwargs.putIfAbsent("compression_trigger", "manual");

            // Restore the checkpointed session state before compressing so the
            // processors operate on the persisted conversation, then persist the
            // compacted state through the same checkpoint save path.
            AgentSession session = compactRunnerSession(sessionId);
            Object resolvedAgent = executionAgent();
            ContextEngine engine = contextEngine(resolvedAgent)
                    .orElseThrow(() -> new IllegalStateException(
                            "Session context engine is unavailable for session_id " + sessionId));
            restoreContextForCompaction(resolvedAgent, session);
            String contextId = effectiveOptions.get("context_id") instanceof String value && !value.isBlank()
                    ? value : null;
            List<String> processorTypes = effectiveOptions.get("processor_types") instanceof List<?> list
                    ? list.stream().filter(Objects::nonNull).map(String::valueOf).toList()
                    : null;
            Object rawResult;
            try {
                rawResult = engine.compressContext(contextId, session, sessionId, processorTypes, kwargs);
                engine.saveContexts(session);
                session.commit();
            } catch (BaseError | AgentExecutionException | IllegalStateException
                    | IllegalArgumentException | UnsupportedOperationException | NullPointerException
                    | ClassCastException | CompletionException | ConcurrentModificationException
                    | SecurityException exception) {
                throw new IllegalStateException("Session compaction failed for session_id " + sessionId
                        + ": " + exception.getMessage(), exception);
            } finally {
                LoggingUtils.setSessionId();
            }
            String result = rawResult instanceof Map<?, ?> map && map.get("result") != null
                    ? String.valueOf(map.get("result"))
                    : String.valueOf(rawResult);
            log.info("Session compaction finished: session_id={}, result={}", sessionId, result);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("session_id", sessionId);
            body.put("result", result);
            if (rawResult instanceof Map<?, ?> map && map.get("state") != null) {
                body.put("state", map.get("state"));
            }
            return body;
        } finally {
            endSessionRequest(sessionId);
        }
    }

    /**
     * Builds the compaction session through the same request-scoped path as a
     * regular query: {@code preRun} restores the checkpointed state, so the
     * compression processors see the persisted conversation.
     *
     * <p>Compaction always forces an explicit session object: the context
     * engine resolves the owning session from the object's identity, reads
     * and writes context state through it, and persists the compacted state
     * through its checkpoint commit, none of which a bare session-id string
     * can carry.</p>
     *
     * @param sessionId session id to restore
     * @return the restored request-scoped session
     */
    private AgentSession compactRunnerSession(String sessionId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(sessionId);
        request.setMessages(List.of(Map.of("role", "user", "content", "[compact]")));
        request.setStream(false);
        Object card = resolveSessionCard();
        AgentSession session = AgentSession.createAgentSession(sessionId, sessionEnvs(request), card);
        session.preRun(Map.of("inputs", buildInputs(request)));
        session.markPreRunDone();
        return session;
    }

    /**
     * Rebuilds the pooled model context for an idle ReAct/Deep session from its checkpointed
     * state before compaction. The per-request release clears the pool, while compact is only
     * valid on idle sessions whose previous request has already completed.
     *
     * @param resolvedAgent resolved Core agent
     * @param session restored idle session
     */
    private static void restoreContextForCompaction(Object resolvedAgent, AgentSession session) {
        Object target = resolvedAgent instanceof DeepAgent deepAgent ? deepAgent.reactAgent() : resolvedAgent;
        if (target instanceof ReActAgent reactAgent) {
            reactAgent.initContext(session);
        }
    }

    private Object resolveAgent() {
        if (!(agent instanceof String agentId)) {
            return agent;
        }
        Object resolved = Runner.resourceMgr().getAgent(agentId).toCompletableFuture().join();
        return resolved != null ? resolved : agentId;
    }

    /**
     * Returns the agent instance actually used for the current request's runtime lifecycle
     * (abort, release and request-scoped session decisions).
     *
     * <p>Subclasses overriding {@link #executeAgent(Map, Object)} or
     * {@link #executeAgentStreaming(Map, Object, List)} to swap in a per-task agent instance
     * must override this hook to return that same instance; otherwise cleanup targets the
     * configured agent instead of the executed one.</p>
     *
     * @return the executed Core agent instance
     */
    protected Object executionAgent() {
        return resolveAgent();
    }

    private static Optional<ContextEngine> contextEngine(Object resolvedAgent) {
        if (resolvedAgent instanceof ReActAgent reactAgent) {
            return Optional.ofNullable(reactAgent.getContextEngine());
        }
        if (resolvedAgent instanceof ControllerAgent controllerAgent) {
            return Optional.ofNullable(controllerAgent.getContextEngine());
        }
        if (resolvedAgent instanceof DeepAgent deepAgent) {
            Object reactAgent = deepAgent.reactAgent();
            if (reactAgent instanceof ReActAgent inner) {
                return contextEngine(inner);
            }
            return Optional.empty();
        }
        if (resolvedAgent instanceof com.openjiuwen.core.singleagent.legacy.agent.BaseAgent legacyAgent) {
            return Optional.ofNullable(legacyAgent.getContextEngine());
        }
        return Optional.empty();
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        String convId = request.getConversationId();
        String query = request.lastUserQuery();
        log.info("JiuwenCoreAgentHandler streamQuery convId={} textLen={} msgCount={}", convId,
                query != null ? query.length() : 0, request.getMessages() != null ? request.getMessages().size() : 0);
        String sessionId = resolveSessionId(request);
        beginSessionRequest(sessionId);
        boolean[] releaseOnExit = {true};
        try {
            boolean[] isTerminal = {false};
            try {
                List<Map<String, Object>> interrupts = new ArrayList<>();
                Object session = runnerSession(request);
                forwardStream(request, observer, session, interrupts, releaseOnExit);
                finishStream(observer, session, interrupts, convId, () -> isTerminal[0] = true);
            } catch (CancellationException ex) {
                if (!isTerminal[0]) {
                    isTerminal[0] = true;
                    observer.onComplete();
                }
            } catch (Exception ex) {
                if (isTerminal[0]) {
                    return;
                }
                isTerminal[0] = true;
                RuntimeException failure = ex instanceof RuntimeException runtimeException
                        ? structuredFailure(runtimeException)
                        : structuredFailure(new RuntimeException(ex));
                try {
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_ERROR, errorEvent(failure)));
                } finally {
                    observer.onError(failure);
                }
            }
        } finally {
            endSessionRequest(sessionId, releaseOnExit[0]);
        }
    }

    private void forwardStream(ServeRequest request, QueryStreamObserver observer, Object session,
            List<Map<String, Object>> interrupts, boolean[] releaseOnExit) {
        String sessionId = resolveSessionId(request);
        Iterator<Object> source = executeAgentStreaming(buildExecutionInputs(request), session,
                List.of(StreamMode.OUTPUT));
        boolean shouldDrainForRelease = isRuntimeReleaseAgent();
        boolean[] isExhausted = {false};
        try {
            while (true) {
                if (observer.isCancelled() || Thread.currentThread().isInterrupted()) {
                    isExhausted[0] = drainCancelledStream(sessionId, session, source, shouldDrainForRelease);
                    return;
                }
                if (!source.hasNext()) {
                    isExhausted[0] = true;
                    return;
                }
                Object normalized = normalizeChunk(source.next());
                if (QueryChunk.TYPE_ERROR.equals(mapToQueryChunkType(normalized))) {
                    throwStreamFailureAfterDrain(source, normalized, shouldDrainForRelease, isExhausted);
                }
                try {
                    forwardChunk(normalized, observer, interrupts);
                } catch (BaseError | AgentExecutionException | IllegalStateException
                        | IllegalArgumentException | UnsupportedOperationException | NullPointerException
                        | ClassCastException | CompletionException | ConcurrentModificationException
                        | SecurityException observerFailure) {
                    if (shouldDrainForRelease) {
                        abortRunningAgent(sessionId, session);
                        try {
                            isExhausted[0] = drainSource(source);
                        } catch (IllegalStateException drainFailure) {
                            observerFailure.addSuppressed(drainFailure);
                        }
                    }
                    throw observerFailure;
                }
            }
        } finally {
            if (!isExhausted[0]) {
                closeQuietly(source);
                if (shouldDrainForRelease) {
                    markPendingRelease(sessionId);
                    releaseOnExit[0] = false;
                }
            }
        }
    }

    private boolean drainCancelledStream(String sessionId, Object session, Iterator<Object> source,
            boolean shouldDrainForRelease) {
        if (!shouldDrainForRelease) {
            closeQuietly(source);
            return true;
        }
        abortRunningAgent(sessionId, session);
        try {
            return drainSource(source);
        } catch (IllegalStateException drainFailure) {
            log.warn("Failed to drain cancelled AgentCore stream for session_id={}", sessionId, drainFailure);
            return false;
        }
    }

    private void throwStreamFailureAfterDrain(Iterator<Object> source, Object normalized,
            boolean shouldDrainForRelease, boolean[] isExhausted) {
        Throwable suppressedFailure = null;
        if (shouldDrainForRelease) {
            try {
                isExhausted[0] = drainSource(source);
            } catch (IllegalStateException drainFailure) {
                suppressedFailure = drainFailure;
            }
        }
        throwStructuredStreamFailure(normalized, suppressedFailure);
    }

    private static void throwStructuredStreamFailure(Object normalized, Throwable suppressedFailure) {
        Optional<AgentFailureDescriptor> descriptor = extractFailureDescriptor(normalized);
        if (descriptor.isEmpty()) {
            IllegalStateException failure = new IllegalStateException(streamErrorMessage(normalized));
            if (suppressedFailure != null) {
                failure.addSuppressed(suppressedFailure);
            }
            throw failure;
        }
        AgentExecutionException failure = new AgentExecutionException(
                streamErrorMessage(normalized), descriptor.get(), null);
        if (suppressedFailure != null) {
            failure.addSuppressed(suppressedFailure);
        }
        throw failure;
    }

    private void forwardChunk(Object normalized, QueryStreamObserver observer,
            List<Map<String, Object>> interrupts) {
        String chunkType = mapToQueryChunkType(normalized);
        if (QueryChunk.TYPE_ERROR.equals(chunkType)) {
            throw toStructuredStreamException(normalized);
        }
        if (QueryChunk.TYPE_INTERRUPT.equals(chunkType) && normalized instanceof Map<?, ?> map) {
            interrupts.add(copyStringMap(map));
        } else {
            observer.onNext(new QueryChunk(chunkType, normalized));
        }
    }

    private static ThreadPoolExecutor createStreamDrainExecutor() {
        AtomicInteger threadIndex = new AtomicInteger();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable,
                            "agentcore-stream-drain-" + threadIndex.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((source, error) ->
                            log.warn("Unhandled exception in AgentCore stream drain thread", error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static ThreadPoolExecutor createPendingReleaseExecutor() {
        AtomicInteger threadIndex = new AtomicInteger();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(4, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable,
                            "agentcore-pending-release-" + threadIndex.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((source, error) ->
                            log.warn("Unhandled exception in AgentCore pending release thread", error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private boolean drainSource(Iterator<Object> source) {
        // Clear the flag so the drain can run; G.CON.10 forbids restoring it via the interrupt API.
        Thread.interrupted();
        Future<Boolean> drainTask;
        try {
            drainTask = STREAM_DRAIN_EXECUTOR.submit(() -> {
                while (source.hasNext()) {
                    source.next();
                }
                return Boolean.TRUE;
            });
        } catch (RejectedExecutionException ex) {
            log.warn("AgentCore stream drain executor is saturated", ex);
            return false;
        }
        long timeoutMs = streamDrainTimeoutMs();
        try {
            return drainTask.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            drainTask.cancel(true);
            log.warn("AgentCore stream drain timed out after {} ms", timeoutMs);
            return false;
        } catch (InterruptedException ex) {
            drainTask.cancel(true);
            log.warn("AgentCore stream drain was interrupted after {} ms", timeoutMs);
            return false;
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("AgentCore stream drain failed", cause);
        }
    }

    /**
     * Returns the maximum time to wait for a cancelled or abnormal Core stream to drain.
     *
     * @return positive drain timeout in milliseconds
     */
    protected long streamDrainTimeoutMs() {
        return DEFAULT_STREAM_DRAIN_TIMEOUT_MS;
    }

    private boolean isRuntimeReleaseAgent() {
        try {
            Object resolved = executionAgent();
            Object target = resolved instanceof DeepAgent deepAgent ? deepAgent.reactAgent() : resolved;
            return target instanceof ReActAgent;
        } catch (BaseError | AgentExecutionException | IllegalStateException
                | IllegalArgumentException | UnsupportedOperationException | NullPointerException
                | ClassCastException | CompletionException | ConcurrentModificationException
                | SecurityException ex) {
            log.debug("Failed to resolve AgentCore release target", ex);
            return false;
        }
    }

    private void abortRunningAgent(String sessionId, Object session) {
        try {
            Object resolved = executionAgent();
            if (resolved instanceof DeepAgent deepAgent) {
                deepAgent.requestAbort(sessionId);
                return;
            }
            if (resolved instanceof ReActAgent && session instanceof AgentSessionApi apiSession) {
                ReActAgent.requestCancel(apiSession);
            }
        } catch (BaseError | AgentExecutionException | IllegalStateException
                | IllegalArgumentException | UnsupportedOperationException | NullPointerException
                | ClassCastException | CompletionException | ConcurrentModificationException
                | SecurityException ex) {
            log.debug("Failed to abort AgentCore stream for session_id={}", sessionId, ex);
        }
    }

    private static void closeQuietly(Iterator<Object> source) {
        if (!(source instanceof AutoCloseable closeable)) {
            return;
        }
        try {
            AutoCloseable.class.getMethod("close").invoke(closeable);
        } catch (ReflectiveOperationException | SecurityException ex) {
            log.debug("Failed to close AgentCore stream after early termination", ex);
        }
    }

    private void finishStream(QueryStreamObserver observer, Object session,
            List<Map<String, Object>> interrupts, String conversationId, Runnable markTerminal) {
        if (!observer.isCancelled() && !interrupts.isEmpty()) {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, normalizeInterrupts(interrupts)));
        }
        if (canExportResponseMetadata(observer, interrupts)) {
            Map<String, Object> metadata = responseMetadata(session);
            markTerminal.run();
            if (metadata.isEmpty()) {
                observer.onComplete();
            } else {
                observer.onComplete(new QueryResponse(null, conversationId, metadata));
            }
            return;
        }
        markTerminal.run();
        observer.onComplete();
    }

    private static boolean canExportResponseMetadata(QueryStreamObserver observer,
            List<Map<String, Object>> interrupts) {
        return !observer.isCancelled() && !Thread.currentThread().isInterrupted() && interrupts.isEmpty();
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        String sessionId = resolveSessionId(request);
        beginSessionRequest(sessionId);
        boolean[] releaseOnExit = {true};
        try {
            FutureTask<QueryResponse> execution = new FutureTask<>(() -> {
                if (supportsInvoke(agent)) {
                    Object session = runnerSession(request);
                    Object rawResult = executeAgent(buildExecutionInputs(request), session);
                    QueryResponse response = toQueryResponse(rawResult, request.getConversationId());
                    if (!isInterruptResponse(response) && !Thread.currentThread().isInterrupted()) {
                        response.setMetadata(responseMetadata(session));
                    }
                    return response;
                }
                return queryViaStreaming(request, releaseOnExit);
            });
            // Run inline to preserve the caller's thread context and interruption state.
            execution.run();
            try {
                return execution.get();
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof Error error) {
                    throw error;
                }
                if (cause instanceof RuntimeException runtimeFailure) {
                    throw structuredFailure(runtimeFailure);
                }
                throw new IllegalStateException("Unexpected checked query failure", cause);
            } catch (InterruptedException failure) {
                // Inline execution is already complete, so get() cannot wait or consume an interrupt.
                throw new IllegalStateException("Completed query execution was interrupted", failure);
            }
        } finally {
            endSessionRequest(sessionId, releaseOnExit[0]);
        }
    }

    private QueryResponse queryViaStreaming(ServeRequest request, boolean[] releaseOnExit) {
        StringBuilder content = new StringBuilder();
        Object lastPayload = null;
        List<Map<String, Object>> interrupts = new ArrayList<>();
        List<StreamMode> streamModes = List.of(StreamMode.OUTPUT);
        String sessionId = resolveSessionId(request);
        Object session = runnerSession(request);
        Iterator<Object> source = executeAgentStreaming(buildExecutionInputs(request), session,
                streamModes);
        boolean shouldDrainForRelease = isRuntimeReleaseAgent();
        boolean[] isExhausted = {false};
        try {
            while (source.hasNext()) {
                Object payload = normalizeChunk(source.next());
                if (QueryChunk.TYPE_ERROR.equals(mapToQueryChunkType(payload))) {
                    throwStreamFailureAfterDrain(source, payload, shouldDrainForRelease, isExhausted);
                }
                lastPayload = payload;
                if (isCoreInteraction(payload) && payload instanceof Map<?, ?> map) {
                    interrupts.add(copyStringMap(map));
                } else {
                    appendContent(payload, content);
                }
            }
            isExhausted[0] = true;
        } finally {
            if (!isExhausted[0]) {
                closeQuietly(source);
                if (shouldDrainForRelease) {
                    markPendingRelease(sessionId);
                    releaseOnExit[0] = false;
                }
            }
        }
        if (!interrupts.isEmpty()) {
            return buildInterruptQueryResponse(normalizeInterrupts(interrupts), request.getConversationId());
        }
        QueryResponse response = buildQueryResponse(lastPayload, content, request.getConversationId());
        if (!Thread.currentThread().isInterrupted()) {
            response.setMetadata(responseMetadata(session));
        }
        return response;
    }

    private static boolean isInterruptResponse(QueryResponse response) {
        return response.getResult() instanceof Map<?, ?> result && result.containsKey("_interrupt");
    }

    /**
     * Reads response metadata from the same request session used by the runner.
     *
     * @param session the request-scoped runner session
     * @return structured response metadata, or an empty map when none is available
     */
    protected Map<String, Object> responseMetadata(Object session) {
        return Map.of();
    }

    /**
     * Converts a Core runner result into a {@link QueryResponse}.
     *
     * @param rawResult the raw agent output
     * @param conversationId the conversation identifier
     * @return the normalized query response
     */
    protected QueryResponse toQueryResponse(Object rawResult, String conversationId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        if (rawResult instanceof Map<?, ?> rawMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) rawMap;
            if (isErrorResult(map)) {
                throw toStructuredStreamException(map);
            }
            Optional<QueryResponse> result1 = getQueryResponse(conversationId, map);
            if (result1.isPresent()) {
                return result1.get();
            }
            String content = extractContent(map, INVOKE_CONTENT_KEYS, true).orElse("");
            result.put("content", content);
            return new QueryResponse(result, conversationId);
        }
        if (rawResult instanceof ControllerOutput controllerOutput) {
            if (!(controllerOutput.getData() instanceof List<?>)) {
                return toQueryResponse(controllerOutput.getData(), conversationId);
            }
            return buildQueryResponseFromControllerOutput(controllerOutput, conversationId);
        }
        if (rawResult instanceof WorkflowOutput workflowOutput) {
            return toQueryResponse(workflowOutput.getResult(), conversationId);
        }
        if (rawResult instanceof OutputSchema output) {
            // Error envelopes are recognized regardless of catalog presence; only the
            // content normalization of non-error results stays catalog-scoped.
            Object normalizedOutput = normalizeChunk(output);
            if (normalizedOutput instanceof Map<?, ?> normalizedMap && isErrorResult(normalizedMap)) {
                throw toStructuredStreamException(normalizedOutput);
            }
            if (modelCatalog != null) {
                return toQueryResponse(normalizedOutput, conversationId);
            }
        }
        result.put("content", stringify(rawResult));
        return new QueryResponse(result, conversationId);
    }

    private static Optional<QueryResponse> getQueryResponse(String conversationId, Map<String, Object> map) {
        if ("interrupt".equals(map.get("result_type")) && map.get("state") instanceof List<?> states) {
            List<Map<String, Object>> interrupts = new ArrayList<>();
            for (Object state : states) {
                Object normalized = normalizeChunk(state);
                if (isCoreInteraction(normalized) && normalized instanceof Map<?, ?> interrupt) {
                    interrupts.add(copyStringMap(interrupt));
                }
            }
            if (!interrupts.isEmpty()) {
                return Optional.of(buildInterruptQueryResponse(normalizeInterrupts(interrupts), conversationId));
            }
        }
        return Optional.empty();
    }

    private QueryResponse buildQueryResponseFromControllerOutput(ControllerOutput controllerOutput,
            String conversationId) {
        StringBuilder content = new StringBuilder();
        Object lastPayload = null;
        Object data = controllerOutput.getData();
        List<Map<String, Object>> interrupts = new ArrayList<>();
        if (data instanceof List<?> items) {
            for (Object item : items) {
                Object payload = normalizeChunk(item);
                if (QueryChunk.TYPE_ERROR.equals(mapToQueryChunkType(payload))) {
                    throw toStructuredStreamException(payload);
                }
                lastPayload = payload;
                if (isCoreInteraction(payload) && payload instanceof Map<?, ?> map) {
                    interrupts.add(copyStringMap(map));
                } else {
                    appendContent(payload, content);
                }
            }
        }
        if (!interrupts.isEmpty()) {
            return buildInterruptQueryResponse(normalizeInterrupts(interrupts), conversationId);
        }
        return buildQueryResponse(lastPayload, content, conversationId);
    }

    private static QueryResponse buildInterruptQueryResponse(Map<String, Object> payload, String conversationId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        Map<String, Object> interrupt = new LinkedHashMap<>(payload);
        result.put("_interrupt", interrupt);
        result.put("content", interrupt.getOrDefault("message", ""));
        return new QueryResponse(result, conversationId);
    }

    private static QueryResponse buildQueryResponse(Object lastPayload, StringBuilder content, String conversationId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("content", !content.isEmpty() ? content.toString() : stringify(lastPayload));
        return new QueryResponse(result, conversationId);
    }

    private static boolean supportsInvoke(Object agent) {
        if (agent == null || agent instanceof String) {
            // Resolved at runtime from agent-id; use streaming unless the instance exposes
            // invoke.
            return false;
        }
        for (Method method : agent.getClass().getMethods()) {
            if (!"invoke".equals(method.getName()) || method.getDeclaringClass() == Object.class) {
                continue;
            }
            // BaseAgent ships default invoke hooks that throw UnsupportedOperationException;
            // only a genuine subclass override counts as a synchronous agent.
            if (method.getDeclaringClass() == com.openjiuwen.core.singleagent.BaseAgent.class) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Builds Core runner input map from a serve request.
     *
     * @param request the ingress request
     * @return the runner inputs map
     */
    protected static Map<String, Object> buildInputs(ServeRequest request) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(INPUT_CONVERSATION_ID, resolveSessionId(request));
        inputs.put(INPUT_MESSAGES, request.getMessages());
        inputs.put(INPUT_USER_ID, request.getUserId());
        inputs.put(INPUT_SPACE_ID, request.getSpaceId());
        if (request.getTenantId() != null) {
            inputs.put(INPUT_TENANT_ID, request.getTenantId());
        }
        Object remoteToolResults = request.getMetadata().get(REMOTE_TOOL_RESULTS);
        if (remoteToolResults instanceof Map<?, ?> resultMap) {
            InteractiveInput interactiveInput = new InteractiveInput();
            interactiveInput.setUserInputs(copyStringMap(resultMap));
            inputs.put(INPUT_QUERY, interactiveInput);
            return inputs;
        }
        String query = request.lastUserQuery();
        List<Map<String, Object>> parts = request.lastUserParts();
        List<Map<String, Object>> requestParts = nonTextParts(parts);
        if (!requestParts.isEmpty()) {
            inputs.put(INPUT_RUN_CONTEXT, Map.of(RUN_CONTEXT_REQUEST_PARTS, requestParts));
        }
        Object modelQuery = multimodalQuery(parts, query);
        if (modelQuery instanceof List || (query != null && !query.isBlank())) {
            inputs.put(INPUT_QUERY, modelQuery);
        }
        return inputs;
    }

    /**
     * Builds an agent-core structured query when the inbound message carries raw image
     * parts. All non-text parts remain available through {@code run_context.request_parts}.
     *
     * @param parts normalized message parts
     * @param query fallback text query
     * @return a content block list for image input, otherwise the original text query
     */
    private static Object multimodalQuery(List<Map<String, Object>> parts, String query) {
        List<Object> blocks = new ArrayList<>();
        boolean hasImage = false;
        boolean hasText = false;
        for (Map<String, Object> part : parts) {
            if (part == null) {
                continue;
            }
            if ("text".equals(part.get("kind"))) {
                Object text = part.get("text");
                if (text instanceof String value && !value.isBlank()) {
                    hasText = true;
                    Map<String, Object> block = new LinkedHashMap<>();
                    block.put("type", "text");
                    block.put("text", value);
                    blocks.add(block);
                }
            } else if (isRawImage(part)) {
                hasImage = true;
                blocks.add(imageBlock(part));
            } else {
                log.debug("Skipping non-image part kind={}", part.get("kind"));
            }
        }
        if (!hasImage) {
            return query;
        }
        if (!hasText && query != null && !query.isBlank()) {
            blocks.add(0, Map.of("type", "text", "text", query));
        }
        return blocks;
    }

    private static boolean isRawImage(Map<String, Object> part) {
        if (!"raw".equals(part.get("kind"))) {
            return false;
        }
        Object bytes = part.get("bytesBase64");
        if (!(bytes instanceof String encoded) || encoded.isBlank()) {
            return false;
        }
        Object mediaType = part.get("mediaType");
        if (mediaType instanceof String type && !type.isBlank()) {
            return type.trim().toLowerCase(Locale.ROOT).startsWith("image/");
        }
        try {
            return ImageMimeSniffer.sniff(Base64.getMimeDecoder().decode(encoded)).isPresent();
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static Map<String, Object> imageBlock(Map<String, Object> part) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "raw");
        source.put("bytes", part.get("bytesBase64"));
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "image");
        block.put("source", source);
        copyPartField(block, part, "mediaType");
        copyPartField(block, part, "filename");
        return block;
    }

    private static void copyPartField(Map<String, Object> target, Map<String, Object> part, String key) {
        Object value = part.get(key);
        if (value instanceof String text && !text.isBlank()) {
            target.put(key, text);
        }
    }

    /**
     * Filters out text parts; only url/raw/data parts are attachment candidates.
     *
     * @param parts normalized message parts
     * @return non-text parts, or an empty list when none
     */
    private static List<Map<String, Object>> nonTextParts(List<Map<String, Object>> parts) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> part : parts) {
            if (part != null && !"text".equals(part.get("kind"))) {
                result.add(part);
            }
        }
        return result;
    }

    private static Map<String, Object> normalizeInterrupts(List<Map<String, Object>> interrupts) {
        if (interrupts.size() == 1) {
            return interrupts.get(0);
        }
        List<Map<String, Object>> items = new ArrayList<>(interrupts.size());
        for (Map<String, Object> interrupt : interrupts) {
            items.add(new LinkedHashMap<>(interrupt));
        }
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("type", INTERACTION_TYPE);
        batch.put("message", "interaction batch");
        batch.put("items", items);
        return batch;
    }

    private static boolean isCoreInteraction(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return false;
        }
        return INTERACTION_TYPE.equals(map.get("type"));
    }

    private static Map<String, Object> copyStringMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    /**
     * Resolves the Core runner session object for a serve request.
     *
     * @param request the ingress request
     * @return the session id, conversation id, or {@link AgentSessionApi}
     */
    protected Object runnerSession(ServeRequest request) {
        String sessionId = resolveSessionId(request);
        if (hasAgentCard(agent) && !useRequestScopedSession(request) && !requiresRequestScopedSession()) {
            return sessionId;
        }
        Object card = resolveSessionCard();
        AgentSessionApi session = AgentSession.createAgentSession(sessionId, sessionEnvs(request), card);
        session.preRun(Map.of("inputs", buildInputs(request)));
        session.markPreRunDone();
        return session;
    }

    /**
     * Whether this handler should build an {@link AgentSessionApi} even for card-backed agents.
     *
     * <p>The default keeps legacy Core behavior for generic agents: card-backed agents receive a
     * string session id and let Runner create its own {@link AgentSessionApi}. Subclasses may opt
     * in when request-scoped envs must be visible to Core tools. ReActAgent/DeepAgent always get a
     * request-scoped session through {@link #requiresRequestScopedSession()} so cancellation and
     * runtime release can address the actual Core session.</p>
     *
     * @param request the serve request
     * @return {@code true} to force an explicit request-scoped session
     */
    protected boolean useRequestScopedSession(ServeRequest request) {
        return false;
    }

    private boolean requiresRequestScopedSession() {
        try {
            Object resolved = executionAgent();
            return resolved instanceof ReActAgent || resolved instanceof DeepAgent;
        } catch (BaseError | AgentExecutionException | IllegalStateException
                | IllegalArgumentException | UnsupportedOperationException | NullPointerException
                | ClassCastException | CompletionException | ConcurrentModificationException
                | SecurityException ex) {
            log.debug("Failed to resolve AgentCore agent for request-scoped session", ex);
            return false;
        }
    }

    private static String resolveSessionId(ServeRequest request) {
        String conversationId = request.getConversationId();
        return conversationId != null && !conversationId.isBlank() ? conversationId : DEFAULT_AGENT_SESSION_ID;
    }

    private Map<String, Object> sessionEnvs(ServeRequest request) {
        Map<String, Object> envs = new LinkedHashMap<>();
        envs.putAll(readAgentConfigEnvs(agent));
        envs.putAll(requestSessionEnvs(request));
        return envs;
    }

    private Object resolveSessionCard() {
        Optional<Object> existingCard = readAgentCard(agent);
        if (existingCard.isPresent()) {
            return existingCard.get();
        }
        String agentId = agent instanceof String stringAgentId
                ? stringAgentId
                : SYNTHETIC_AGENT_ID_PREFIX + syntheticAgentClassName();
        String agentName = agent instanceof String stringAgentId ? stringAgentId : syntheticAgentDisplayName();
        return new BaseCard(agentId, agentName, "Synthetic card for AgentCore session");
    }

    /**
     * Builds request-scoped envs without mutating the Agent config env map.
     *
     * @param request request whose identity fields are copied to the Session envs
     * @return request-scoped Session envs
     */
    protected Map<String, Object> requestSessionEnvs(ServeRequest request) {
        Map<String, Object> envs = new LinkedHashMap<>();
        putIfNotBlank(envs, INPUT_CONVERSATION_ID, request.getConversationId());
        putIfNotBlank(envs, INPUT_USER_ID, request.getUserId());
        putIfNotBlank(envs, INPUT_SPACE_ID, request.getSpaceId());
        putIfNotBlank(envs, INPUT_TENANT_ID, request.getTenantId());
        return envs;
    }

    private static void putIfNotBlank(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private static Map<String, Object> readAgentConfigEnvs(Object target) {
        Optional<Object> config = readProperty(target, "getConfig", "config");
        Optional<Object> envs = config.flatMap(value -> readProperty(value, "getEnvs", "envs"));
        Object envsValue = envs.orElseGet(Map::of);
        if (!(envsValue instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (key != null) {
                result.put(String.valueOf(key), value);
            }
        });
        return result;
    }

    private String syntheticAgentClassName() {
        return agent != null ? agent.getClass().getName() : "unknown";
    }

    private String syntheticAgentDisplayName() {
        return agent != null ? agent.getClass().getSimpleName() : "unknown";
    }

    private static Optional<Object> readAgentCard(Object target) {
        return readProperty(target, "getCard", "card");
    }

    private static boolean hasAgentCard(Object target) {
        return readAgentCard(target).isPresent();
    }

    private static Optional<Object> readProperty(Object target, String getterName, String fieldName) {
        if (target == null) {
            return Optional.empty();
        }
        try {
            Method getter = target.getClass().getMethod(getterName);
            return Optional.ofNullable(getter.invoke(target));
        } catch (ReflectiveOperationException ignored) {
            // Fall through to field access.
        }
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return Optional.ofNullable(field.get(target));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Normalizes a Core stream chunk into a service-layer payload map.
     *
     * @param chunk the raw stream chunk
     * @return the normalized payload
     */
    protected static Object normalizeChunk(Object chunk) {
        if (chunk instanceof OutputSchema output) {
            // Keep the service protocol for both current ReAct and legacy/DeepAgent envelopes.
            if (INTERACTION_TYPE.equals(output.getType()) || InterruptConstants.INTERACTION.equals(output.getType())) {
                log.info("JiuwenCoreAgentHandler interrupt detected type={}", output.getType());
                return toInterruptData(output);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", output.getType());
            data.put("index", output.getIndex());
            data.put("payload", output.getPayload());
            return data;
        }
        if (chunk instanceof TraceSchema trace) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", trace.getType());
            data.put("payload", trace.getPayload());
            return data;
        }
        if (chunk instanceof Map<?, ?>) {
            return chunk;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "chunk");
        data.put("data", chunk);
        return data;
    }

    /**
     * Maps the internal agent-core OutputSchema type to a standard
     * {@link QueryChunk} type, so downstream code never sees agent-core-internal
     * type strings. Interrupt and error signals keep distinct top-level types;
     * every other chunk (the final answer included) is a plain
     * {@link QueryChunk#TYPE_CHUNK} — its fine-grained type travels transparently
     * inside the chunk's own {@code {type,index,payload}} envelope.
     *
     * @param normalized
     *            the normalized chunk data
     * @return the QueryChunk type string
     */
    private String mapToQueryChunkType(Object normalized) {
        if (!(normalized instanceof Map<?, ?> m)) {
            return QueryChunk.TYPE_CHUNK;
        }
        if (INTERACTION_TYPE.equals(m.get("type"))) {
            return QueryChunk.TYPE_INTERRUPT;
        }
        if (QueryChunk.TYPE_ERROR.equals(m.get("type")) || isErrorResult(m)) {
            return QueryChunk.TYPE_ERROR;
        }
        return QueryChunk.TYPE_CHUNK;
    }

    private boolean isErrorResult(Map<?, ?> result) {
        if (QueryChunk.TYPE_ERROR.equals(result.get("type")) || "error".equals(result.get("result_type"))) {
            return true;
        }
        if ("answer".equals(result.get("type")) && result.get("payload") instanceof Map<?, ?> payload) {
            return "error".equals(payload.get("result_type"))
                    || payload.get("output") instanceof Map<?, ?> output && isDeepTaskLoopFailure(output);
        }
        return isDeepTaskLoopFailure(result);
    }

    private boolean isDeepTaskLoopFailure(Map<?, ?> result) {
        // DeepAgent.awaitRoundCompletion returns {error: ...} when the task event handler
        // fails. runTaskLoop exposes it as final_result without adding result_type.
        // Inspect only this standard final result, never historical rounds or business output.
        return "deep_agent_result".equals(result.get("type"))
                && result.get("final_result") instanceof Map<?, ?> last
                && last.get("result_type") == null && last.get("error") instanceof String error
                && !error.isBlank() && resolveAgent() instanceof DeepAgent;
    }

    private static RuntimeException toStreamException(Object normalized) {
        return new IllegalStateException(streamErrorMessage(normalized));
    }

    /**
     * Builds the exception thrown for an error chunk, reconstructing a structured failure
     * descriptor when the agent framework attached failure fields to the chunk payload.
     *
     * @param normalized normalized error chunk
     * @return structured execution exception when the chunk carries failure fields, otherwise a
     *         plain stream exception
     */
    private static RuntimeException toStructuredStreamException(Object normalized) {
        Optional<AgentFailureDescriptor> descriptor = extractFailureDescriptor(normalized);
        if (descriptor.isEmpty()) {
            return toStreamException(normalized);
        }
        return new AgentExecutionException(streamErrorMessage(normalized), descriptor.get(), null);
    }

    /**
     * Extracts a failure descriptor from a normalized error chunk. The agent framework attaches
     * {@code {code, numericCode, retryable}} under the answer payload's {@code failure} key; a
     * top-level {@code failure} entry is accepted as well.
     *
     * @param normalized normalized error chunk
     * @return failure descriptor, or empty when the chunk carries no complete failure fields
     */
    private static Optional<AgentFailureDescriptor> extractFailureDescriptor(Object normalized) {
        if (!(normalized instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        Object failure = map.get("failure");
        if (failure == null && map.get("payload") instanceof Map<?, ?> payload) {
            failure = payload.get("failure");
        }
        if (!(failure instanceof Map<?, ?> failureMap)
                || !(failureMap.get("code") instanceof String code) || code.isBlank()) {
            return Optional.empty();
        }
        Integer numericCode = null;
        if (failureMap.get("numericCode") instanceof Number number) {
            numericCode = number.intValue();
        }
        boolean isRetryable = Boolean.TRUE.equals(failureMap.get("retryable"));
        return Optional.of(new AgentFailureDescriptor(code, numericCode, isRetryable));
    }

    private static String streamErrorMessage(Object normalized) {
        return extractContent(normalized, STREAM_CONTENT_KEYS, false)
                .filter(content -> !content.isBlank())
                .or(() -> extractContent(normalized, ERROR_CONTENT_KEYS, false)
                        .filter(content -> !content.isBlank()))
                .orElse("AgentCore streaming execution failed");
    }

    private RuntimeException structuredFailure(RuntimeException failure) {
        RuntimeException structured = legacyStructuredFailure(failure);
        if (modelCatalog == null) {
            return structured;
        }
        AgentFailureDescriptor descriptor = structured instanceof AgentExecutionException execution
                ? execution.getDescriptor() : new AgentFailureDescriptor("AGENT_EXECUTION_FAILED", null, false);
        return new AgentExecutionException("Agent execution failed", descriptor, failure);
    }

    private static RuntimeException legacyStructuredFailure(RuntimeException failure) {
        if (failure instanceof AgentExecutionException) {
            return failure;
        }
        Throwable current = failure;
        while (current != null) {
            if (current instanceof BaseError baseError) {
                String code = baseError.getStatus() == null ? "AGENT_CORE_ERROR" : baseError.getStatus().name();
                AgentFailureDescriptor descriptor = new AgentFailureDescriptor(code, baseError.getCode(),
                        baseError.isRecoverable());
                return new AgentExecutionException(baseError.getMessage(), descriptor, failure);
            }
            if (current instanceof SessionBusyException busy) {
                return new AgentExecutionException(busy.getMessage(),
                        new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), busy);
            }
            current = current.getCause();
        }
        return failure;
    }

    /**
     * Extracts structured interrupt data from an InteractionOutput payload.
     *
     * @param output
     *            the OutputSchema containing the interaction payload
     * @return structured interrupt data map
     */
    private static Map<String, Object> toInterruptData(OutputSchema output) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", INTERACTION_TYPE);
        data.put("index", output.getIndex());
        Object payload = output.getPayload();
        data.put("payload", payload);

        if (payload instanceof InteractionOutput io) {
            extractInteractionData(io, data);
        }
        return data;
    }

    private static void extractInteractionData(InteractionOutput io, Map<String, Object> data) {
        Object value = io.getValue();
        if (value instanceof String message && !message.isBlank()) {
            data.put("message", message);
            return;
        }
        if (value instanceof InterruptRequest req) {
            Map<String, Object> context = req.getExtraFields();
            if (req.getMessage() != null) {
                data.put("message", req.getMessage());
            }
            if (context != null && !context.isEmpty()) {
                data.put("context", context);
            }
            if (value instanceof ToolCallInterruptRequest tcr) {
                extractToolCallData(tcr, data);
            }
        }
    }

    private static void extractToolCallData(ToolCallInterruptRequest tcr, Map<String, Object> data) {
        if (tcr.getToolCallId() != null) {
            data.put("toolCallId", tcr.getToolCallId());
        }
        if (tcr.getToolName() != null) {
            data.put("toolName", tcr.getToolName());
        }
    }

    /**
     * Appends textual content from a normalized chunk into the aggregate buffer.
     *
     * @param payload the normalized chunk payload
     * @param content the aggregate content buffer
     */
    protected static void appendContent(Object payload, StringBuilder content) {
        if (!(payload instanceof Map<?, ?> map)) {
            return;
        }
        Object rawPayload = map.get("payload");
        Optional<String> text = extractContent(map, STREAM_CONTENT_KEYS, false);
        if (rawPayload != null) {
            Optional<String> payloadText = extractContent(rawPayload, STREAM_CONTENT_KEYS, false);
            text = payloadText.isPresent() ? payloadText : text;
        }
        if (text.isEmpty()) {
            return;
        }
        Object type = map.get("type");
        String typeText = type == null ? "" : String.valueOf(type);
        if ("answer".equals(typeText) && !content.isEmpty()) {
            return;
        }
        content.append(text.get());
    }

    /**
     * Builds a standard error event map for stream observers.
     *
     * @param ex the failure exception
     * @return the error event map
     */
    protected static Map<String, Object> errorEvent(Exception ex) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("type", "error");
        error.put("error", ex.getMessage() != null ? ex.getMessage() : ex.toString());
        if (ex instanceof AgentExecutionException executionException) {
            error.put("failure", executionException.getDescriptor());
        }
        return error;
    }

    private static Optional<String> extractContent(Object value, List<String> contentKeys,
            boolean shouldUseMapFallback) {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof ControllerOutput controllerOutput) {
            return extractContent(controllerOutput.getData(), contentKeys, shouldUseMapFallback);
        }
        if (value instanceof WorkflowOutput workflowOutput) {
            return extractContent(workflowOutput.getResult(), contentKeys, shouldUseMapFallback);
        }
        if (value instanceof OutputSchema outputSchema) {
            return extractContent(outputSchema.getPayload(), contentKeys, shouldUseMapFallback);
        }
        if (value instanceof Map<?, ?> map) {
            return extractMapContent(map, contentKeys, shouldUseMapFallback);
        }
        if (value instanceof Iterable<?> values) {
            return extractIterableContent(values, contentKeys, shouldUseMapFallback);
        }
        String content = stringify(value);
        return content.isEmpty() ? Optional.empty() : Optional.of(content);
    }

    private static Optional<String> extractMapContent(Map<?, ?> map, List<String> contentKeys,
            boolean shouldUseMapFallback) {
        if (map.isEmpty()) {
            return Optional.empty();
        }
        for (String key : contentKeys) {
            Optional<String> nested = extractContent(map.get(key), contentKeys, shouldUseMapFallback);
            if (nested.isPresent()) {
                return nested;
            }
        }
        if (map.size() == 1) {
            return extractContent(map.values().iterator().next(), contentKeys, shouldUseMapFallback);
        }
        return shouldUseMapFallback ? Optional.of(stringify(map)) : Optional.empty();
    }

    private static Optional<String> extractIterableContent(Iterable<?> values, List<String> contentKeys,
            boolean shouldUseMapFallback) {
        StringBuilder content = new StringBuilder();
        for (Object item : values) {
            extractContent(item, contentKeys, shouldUseMapFallback).ifPresent(content::append);
        }
        return content.isEmpty() ? Optional.empty() : Optional.of(content.toString());
    }

    /**
     * Converts a value to a non-null string representation.
     *
     * @param value the value to stringify
     * @return the string form, or empty string when null
     */
    protected static String stringify(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
