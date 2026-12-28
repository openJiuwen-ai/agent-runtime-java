/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.openjiuwen.service.app.concurrency.ExecutionTicket;
import com.openjiuwen.service.app.concurrency.RequestExecutionSignal;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * A2A SDK {@link AgentExecutor} implementation — the sole bridge between the
 * A2A SDK event pipeline and the internal {@link ServeOrchestrator} →
 * AgentHandler chain.
 *
 * <p>
 * Delegates execution to the orchestrator and owns the A2A protocol projection:
 * interrupt data is stored in task status metadata and restored only for an
 * {@code INPUT_REQUIRED} task resume.
 *
 * <p>
 * Authoritative admission control: {@link #execute(RequestContext, AgentEmitter)}
 * (SDK entry) and {@code continueTask} (callback continuation entry) both funnel
 * into {@code executeRequest}, which runs the unified two-level admission
 * classification and acquires a quota slot up front. When the transport entry point has
 * already acquired a permit (see {@link #PRE_ACQUIRED_ADMISSION_KEY}), the
 * executor adopts it instead of acquiring a second one, so a request admitted at
 * the HTTP boundary can never be re-rejected inside the SDK pipeline. Rejection
 * throws an {@link A2AError} before any task state transition. Under the
 * consequence-landed release model (DFX-006) the executor's {@code finally}
 * only marks the round as execution-done via the admission-release
 * coordinator; the permit is released when the round's terminal or
 * interrupted event has been consumed by the event processor, with a TTL
 * fallback for lost consequences. A {@link TaskAdmissionListener} brackets
 * the same permit scope, so listeners observe exactly the tasks occupying
 * admission quota.
 *
 * @since 0.1.0
 */
public class A2AAgentExecutor implements AgentExecutor, AutoCloseable {
    /**
     * Error message carried by the A2AError thrown when admission is rejected:
     * a neutral text that leaks no internal detail; the machine-readable reason
     * travels in {@code details.businessCode} (see {@link TaskAdmissionService}).
     * Package-visible for rejection-path assertions.
     */
    static final String ADMISSION_REJECTED_MESSAGE = "Agent Runtime is temporarily unavailable";

    /**
     * {@code ServerCallContext} state key set by a transport entry point after it
     * has already acquired an admission permit for the request. The value is the
     * single source of truth defined by {@link TaskAdmissionService}; the agent
     * executor atomically removes the marker and adopts the permit instead of
     * acquiring a second one, and the permit's release then follows the
     * consequence-landed lifecycle owned by the coordinator. Entries without the
     * marker (e.g. the callback continuation) acquire a permit themselves.
     */
    static final String PRE_ACQUIRED_ADMISSION_KEY = TaskAdmissionService.HANDOVER_MARKER_KEY;

    private static final Logger log = LoggerFactory.getLogger(A2AAgentExecutor.class);

    private static final String INTERRUPT = "_interrupt";

    /**
     * Non-streaming counterpart of the cancel chunk.
     */
    private static final String CANCEL = "_cancel";

    private static final String GENERIC_EXECUTION_ERROR = "AGENT_EXECUTION_FAILED";

    /**
     * Dead-time bound for waiting on the in-flight queue to drain before closing
     * the stream. The wait returns as soon as the queue actually drains; on timeout
     * the queue stays open so a late interrupted status can still be delivered. The
     * bound is set generously because under
     * a high-latency Redis task store the event-bus processor persists each
     * backed-up streaming event with a blocking round-trip, so a large backlog can
     * take a while to clear.
     */
    private static final long CLOSE_DRAIN_TIMEOUT_MS = 60000L;

    /**
     * Poll interval while waiting for in-flight events to drain.
     */
    private static final long CLOSE_DRAIN_POLL_MS = 15L;

    private static final String INPUT_SCOPE = "runtime.deferredInputScope";
    private static final String INPUT_IDS = "runtime.deferredInputIds";
    private static final String WAITING_REMOTE_STATE = "waiting_remote";
    private static final String PRE_CLAIMED = "runtime.a2a.preClaimed";
    private static final String ROUND_TOKEN = "runtime.a2a.executionRoundId";
    private static final String REMOTE_BATCH_ID = "runtime.remoteBatchId";
    private static final String PARENT_TASK_ID = "runtime.parentTaskId";
    private static final String REMOTE_TOOL_INPUTS = "runtime.remoteToolInputs";
    private static final String CORRELATION_METADATA = "runtime.a2a.correlationId";
    private static final String BATCH_ID = "batchId";

    private final ServeOrchestrator orchestrator;

    private final A2AProtocolAdapter adapter;

    private final TaskAdmissionGate admissionGate;

    private final TaskAdmissionListener admissionListener;

    private final AdmissionReleaseCoordinator admissionCoordinator;

    private final TaskAdmissionRuntime admissionRuntime;

    private java.util.function.Consumer<ServeRequest> deferredDispatch = request -> {
    };

    private final A2ADeferredInputQueue deferredInputs = new A2ADeferredInputQueue(4096, 64);

    private org.a2aproject.sdk.server.tasks.TaskStore deferredTaskStore;

    private final ChunkMapper chunkMapper = new ChunkMapper();

    private final ConcurrentMap<String, AtomicBoolean> activeCancellations = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, WaitingRound> waitingRounds = new ConcurrentHashMap<>();

    private volatile AsyncRuntimeHooks asyncHooks;

    private volatile boolean isAsyncDelegationEnabled;

    public A2AAgentExecutor(ServeOrchestrator orchestrator, A2AProtocolAdapter adapter) {
        this(orchestrator, adapter, null, null, null);
    }

    /**
     * Constructs the agent executor with an admission gate.
     *
     * @param orchestrator the serve orchestrator
     * @param adapter the A2A protocol adapter
     * @param admissionGate the task admission gate; must be {@code null} —
     *        these legacy constructors cannot supply the coordinator a
     *        bounded gate requires
     * @throws IllegalArgumentException when {@code admissionGate} is non-null —
     *         use the five-argument constructor with an
     *         {@code AdmissionReleaseCoordinator} instead
     */
    public A2AAgentExecutor(ServeOrchestrator orchestrator, A2AProtocolAdapter adapter,
            TaskAdmissionGate admissionGate) {
        this(orchestrator, adapter, admissionGate, null, null);
    }

    /**
     * Constructs the agent executor with an admission gate and listener.
     *
     * @param orchestrator the serve orchestrator
     * @param adapter the A2A protocol adapter
     * @param admissionGate the task admission gate; must be {@code null} —
     *        these legacy constructors cannot supply the coordinator a
     *        bounded gate requires
     * @param admissionListener the admission lifecycle listener; {@code null}
     *        disables quota-occupancy tracking
     * @throws IllegalArgumentException when {@code admissionGate} is non-null —
     *         use the five-argument constructor with an
     *         {@code AdmissionReleaseCoordinator} instead
     */
    public A2AAgentExecutor(ServeOrchestrator orchestrator, A2AProtocolAdapter adapter, TaskAdmissionGate admissionGate,
            TaskAdmissionListener admissionListener) {
        this(orchestrator, adapter, admissionGate, admissionListener, null);
    }

    /**
     * Constructs the agent executor with an admission gate, listener and the
     * admission-release coordinator (DFX-006).
     *
     * @param orchestrator the serve orchestrator
     * @param adapter the A2A protocol adapter
     * @param admissionGate the task admission gate; {@code null} disables admission control
     * @param admissionListener the admission lifecycle listener; {@code null}
     *        disables quota-occupancy tracking
     * @param admissionCoordinator the admission-release coordinator owning the
     *        permit lifecycle; required when a gate is present
     * @throws IllegalArgumentException when {@code admissionGate} is non-null
     *         but {@code admissionCoordinator} is null — a bounded gate without
     *         the coordinator would silently revert to the pre-DFX-006
     *         execution-time release contract
     * @since 0.1.4
     */
    public A2AAgentExecutor(ServeOrchestrator orchestrator, A2AProtocolAdapter adapter, TaskAdmissionGate admissionGate,
            TaskAdmissionListener admissionListener, AdmissionReleaseCoordinator admissionCoordinator) {
        if (admissionGate != null && admissionCoordinator == null) {
            throw new IllegalArgumentException("an admission gate requires an AdmissionReleaseCoordinator (DFX-006)");
        }
        this.orchestrator = orchestrator;
        this.adapter = adapter;
        this.admissionGate = admissionGate;
        this.admissionListener = admissionListener;
        this.admissionCoordinator = admissionCoordinator;
        this.admissionRuntime = admissionCoordinator == null ? null : admissionCoordinator.taskAdmissionRuntime();
    }

    /**
     * Uses the existing task store to rebuild evicted waiting-task indexes.
     *
     * @param taskStore existing runtime task store
     */
    public void setDeferredTaskStore(org.a2aproject.sdk.server.tasks.TaskStore taskStore) {
        deferredTaskStore = java.util.Objects.requireNonNull(taskStore);
    }

    /**
     * Enqueues an authorized input for the current task without invoking a second agent execution.
     *
     * @param request authenticated request to enqueue
     * @param messageId input deduplication identity
     * @return enqueue result code
     */
    public String deferInput(ServeRequest request, String messageId) {
        var scope = inputScope(request);
        Optional<String> task = deferredInputs.task(scope);
        if (task.isEmpty() && !deferredInputs.hasScope(scope)) {
            task = recoverWaitingTask(scope);
        }
        if (task.isEmpty()) {
            return "NO_TARGET";
        }
        if (deferredTaskStore != null && deferredInputs.idle(scope, task.get())) {
            Task stored = deferredTaskStore.get(task.get());
            if (stored == null || stored.status() == null || stored.status().state().isFinal()) {
                deferredInputs.discardIdle(scope, task.get());
                return "NO_TARGET";
            }
        }
        Map<String, Object> metadata = new LinkedHashMap<>(request.getMetadata());
        metadata.put("runtime.parentTaskId", task.get());
        request.setMetadata(metadata);
        var result = deferredInputs.offer(scope, task.get(), messageId, request);
        if (result == A2ADeferredInputQueue.Offer.ACCEPTED
                || result == A2ADeferredInputQueue.Offer.DUPLICATE && hasDeferredInput(request, task.get())) {
            deferredDispatch.accept(request);
        }
        return result.name();
    }

    private static Map<String, Object> scopeData(A2ADeferredInputQueue.Scope scope) {
        return Map.of("tenant", scope.tenant(), "space", scope.space(), "user", scope.user(), "agent", scope.agent(),
                "conversation", scope.conversation());
    }

    private Optional<String> recoverWaitingTask(A2ADeferredInputQueue.Scope scope) {
        if (deferredTaskStore == null) {
            return Optional.empty();
        }
        Task found = null;
        String token = null;
        var seen = new java.util.HashSet<String>();
        do {
            var page = deferredTaskStore.list(org.a2aproject.sdk.spec.ListTasksParams.builder()
                    .contextId(scope.conversation()).pageToken(token).historyLength(0).includeArtifacts(false).build());
            if (page == null || page.tasks() == null) {
                return Optional.empty();
            }
            for (Task task : page.tasks()) {
                if (!matchesWaitingTask(task, scope)) {
                    continue;
                }
                if (found != null && !found.id().equals(task.id())) {
                    return Optional.empty(); // Untargeted control cannot choose among concurrent tasks.
                }
                found = task;
            }
            token = page.nextPageToken();
            if (token != null && !token.isBlank() && !seen.add(token)) {
                return Optional.empty();
            }
        } while (token != null && !token.isBlank());
        if (found == null || !matchesWaitingTask(deferredTaskStore.get(found.id()), scope)) {
            return Optional.empty();
        }
        var ids = new java.util.HashSet<String>();
        Object raw = found.status().message().metadata().get(INPUT_IDS);
        if (raw instanceof List<?> values) {
            values.stream().filter(String.class::isInstance).map(String.class::cast).forEach(ids::add);
        }
        return deferredInputs.restore(scope, found.id(), ids) ? Optional.of(found.id()) : Optional.empty();
    }

    private static boolean matchesWaitingTask(Task task, A2ADeferredInputQueue.Scope scope) {
        return task != null && scope.conversation().equals(task.contextId()) && task.status() != null
                && task.status().state() == TaskState.TASK_STATE_INPUT_REQUIRED && task.status().message() != null
                && task.status().message().role() == Message.Role.ROLE_AGENT
                && task.status().message().metadata() != null
                && scopeData(scope).equals(task.status().message().metadata().get(INPUT_SCOPE));
    }

    /**
     * Whether this authenticated scope has a uniquely identifiable waiting task. Does not execute it.
     *
     * @param request authenticated request identifying the scope
     * @return whether a unique waiting task can be recovered
     */
    public boolean hasWaitingInput(ServeRequest request) {
        return recoverWaitingTask(inputScope(request)).isPresent();
    }

    /**
     * Binds the runtime-owned deferred dispatch; no business control service is introduced.
     *
     * @param dispatch serial continuation dispatcher
     */
    public void setDeferredDispatch(java.util.function.Consumer<ServeRequest> dispatch) {
        deferredDispatch = java.util.Objects.requireNonNull(dispatch);
    }

    void discardDeferredInput(ServeRequest request, String taskId) {
        deferredInputs.discardIdle(inputScope(request), taskId);
    }

    boolean hasDeferredInput(ServeRequest request, String taskId) {
        return deferredInputs.hasIdleInput(inputScope(request), taskId);
    }

    void executeDeferred(RequestContext context, ServeRequest target, AgentEmitter emitter) {
        AdmissionScope deferredAdmissionScope = AdmissionScope.take(admissionRuntime, context);
        var lease = deferredInputs.claim(inputScope(target), context.getTaskId());
        if (lease.isEmpty()) {
            deferredAdmissionScope.cleanup();
            return;
        }
        ServeRequest request = lease.get().input();
        Optional<Map<?, ?>> storedInterrupt = context.getTask() == null
                ? Optional.empty()
                : findStoredInterrupt(context.getTask());
        if (storedInterrupt.filter(A2AAgentExecutor::isPureWaitInterrupt).isPresent()) {
            deferredInputs.release(lease.get(), true);
            deferredAdmissionScope.cleanup();
            log.info("Discarding deferred input while parent task waits on a remote batch taskId={}",
                    context.getTaskId());
            return;
        }
        var metadata = new LinkedHashMap<>(request.getMetadata());
        storedInterrupt.ifPresent(value -> metadata.put(INTERRUPT, value));
        request.setMetadata(metadata);
        InputRound round = new InputRound(lease.get(), false);
        round.admissionScope = deferredAdmissionScope;
        try {
            executeOwnedRequest(context, A2AMessageContext.from(context), request, emitter, round);
        } finally {
            round.admissionScope.cleanup();
            if (round.hasStarted) {
                releaseInputRound(round, request);
            } else {
                deferredInputs.retry(round.lease);
            }
        }
    }

    /**
     * Binds the async runtime hooks provided by the orchestrator/coordinator.
     *
     * @param hooks async runtime hooks; null keeps sync behavior
     */
    public void setAsyncHooks(AsyncRuntimeHooks hooks) {
        this.asyncHooks = hooks;
    }

    /**
     * Enables or disables async suspension handling for this executor.
     *
     * @param isEnabled whether async delegation mode is enabled
     */
    public void setAsyncDelegationEnabled(boolean isEnabled) {
        this.isAsyncDelegationEnabled = isEnabled;
    }

    @Override
    public void execute(RequestContext ctx, AgentEmitter emitter) {
        try {
            A2AMessageContext msgCtx = A2AMessageContext.from(ctx);
            ServeRequest req = adapter.toServeRequest(msgCtx);
            if (ctx.getCallContext().getState().get("_a2a_stream") instanceof Boolean isStream) {
                req.setStream(isStream);
            }

            Task task = ctx.getTask();
            boolean isInputRequiredResume = task != null && task.status() != null
                    && task.status().state() == TaskState.TASK_STATE_INPUT_REQUIRED;
            Map<String, Object> metadata = new LinkedHashMap<>(req.getMetadata());
            metadata.remove(INTERRUPT);
            if (isInputRequiredResume) {
                Optional<Map<?, ?>> storedInterrupt = findStoredInterrupt(task);
                if (storedInterrupt.isPresent()) {
                    metadata.put(INTERRUPT, storedInterrupt.get());
                }
            }
            req.setMetadata(metadata);
            executeRequest(ctx, msgCtx, req, emitter, task == null);
        } finally {
            returnPreAcquiredAdmissionIfUnused(ctx);
        }
    }

    /**
     * Returns a transport pre-acquired admission permit when execution exits before
     * {@link #executeOwnedRequest} adopts it (for example an async classification rejection).
     * The marker removal is atomic, so an adopted permit is left to the round lease and this
     * compensation is a no-op.
     *
     * @param ctx request context carrying the pre-acquired admission marker
     */
    private void returnPreAcquiredAdmissionIfUnused(RequestContext ctx) {
        if (ctx == null || ctx.getCallContext() == null) {
            return;
        }
        abandonUnconsumedAdmissionScope(ctx);
        if (ctx.getCallContext().getState() == null) {
            return;
        }
        if (ctx.getCallContext().getState().remove(PRE_ACQUIRED_ADMISSION_KEY) == null) {
            return;
        }
        if (admissionCoordinator != null) {
            admissionCoordinator.release();
        } else if (admissionGate != null) {
            admissionGate.release();
        } else {
            log.debug("No admission permit owner to release taskId={}", ctx.getTaskId());
        }
        if (admissionGate != null) {
            log.warn("[CONCURRENCY] admission_returned reason=\"executor_pre_adoption_failure\" "
                    + "currentActive={} maxConcurrent={}", admissionGate.currentCount(), admissionGate.limit());
        }
    }

    private void abandonUnconsumedAdmissionScope(RequestContext ctx) {
        if (ctx == null || ctx.getCallContext() == null) {
            return;
        }
        AdmissionScope scope = AdmissionScope.take(admissionRuntime, ctx);
        scope.cleanup();
    }

    void continueTask(RequestContext ctx, ServeRequest request, AgentEmitter emitter) {
        try {
            executeRequest(ctx, A2AMessageContext.from(ctx), request, emitter, false);
        } finally {
            returnPreAcquiredAdmissionIfUnused(ctx);
        }
    }

    private void executeRequest(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter,
            boolean isNewTask) {
        AdmissionScope scope = AdmissionScope.take(admissionRuntime, ctx);
        Optional<A2ADeferredInputQueue.Lease> lease;
        try {
            boolean isResuming = ctx.getTask() != null && ctx.getTask().status() != null
                    && ctx.getTask().status().state() == TaskState.TASK_STATE_INPUT_REQUIRED;
            lease = isResuming
                    ? deferredInputs.resume(inputScope(req), msgCtx.getTaskId())
                    : deferredInputs.begin(inputScope(req), msgCtx.getTaskId());
        } catch (RuntimeException | Error failure) {
            scope.cleanup();
            throw failure;
        }
        if (lease.isEmpty()) {
            scope.markDeterministicNonExecution();
            scope.cleanup();
            throw new A2AError(A2AErrorCodes.INTERNAL.code(), "Conversation already executing",
                    Map.of("businessCode", "CONVERSATION_BUSY"));
        }
        var round = new InputRound(lease.get(), isNewTask);
        round.taskId = msgCtx.getTaskId();
        round.admissionScope = scope;
        try {
            RequestClassification classification = classifyRequest(ctx, msgCtx, req);
            if (classification.kind == RequestKind.REJECT) {
                markDeterministicNonExecution(round);
                deferredInputs.release(round.lease, false);
                throw asyncRejected(classification.rejectCode);
            }
            round.kind = classification.kind;
            round.parentTaskId = classification.parentTaskId;
            round.batchId = classification.batchId;
            round.requestRoundToken = classification.roundToken;
            executeOwnedRequest(ctx, msgCtx, req, emitter, round);
        } finally {
            round.admissionScope.cleanup();
            releaseInputRound(round, req);
        }
    }

    private void executeOwnedRequest(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req,
            AgentEmitter emitter, InputRound round) {
        AdmissionScope scope = round.admissionScope;
        boolean hasExecutionTicket = ensureAdmissionPermit(ctx, req, round);
        Optional<AdmissionReleaseCoordinator.ReleaseLease> roundLease = !hasExecutionTicket
                && admissionCoordinator != null
                ? admissionCoordinator.register(msgCtx.getTaskId(), req.getConversationId(), admissionListener)
                : Optional.empty();
        boolean shouldCompleteRound = true;
        try {
            notifyAdmittedIfNeeded(msgCtx, req, hasExecutionTicket);
            executeAdmitted(ctx, msgCtx, req, emitter, round);
        } catch (AsyncRejectedError rejected) {
            // The admitted round was rejected before startWork emitted any consequence; return the
            // permit immediately instead of parking it until the release TTL (or forever when disabled).
            shouldCompleteRound = releaseRejectedRound(hasExecutionTicket, roundLease, scope);
            throw rejected;
        } finally {
            if (shouldCompleteRound) {
                completeOwnedRound(hasExecutionTicket, roundLease, scope);
            }
        }
    }

    private boolean ensureAdmissionPermit(RequestContext ctx, ServeRequest req, InputRound round) {
        AdmissionScope scope = round.admissionScope;
        boolean hasExecutionTicket = scope != null && scope.hasExecutionTicket();
        boolean hasLegacyMarker = consumePreAcquiredAdmission(ctx);
        if (hasExecutionTicket || hasLegacyMarker || admissionGate == null) {
            return hasExecutionTicket;
        }
        Optional<String> eventRejection = admissionCoordinator.checkEventSafety();
        if (eventRejection.isPresent()) {
            markDeterministicNonExecution(round);
            logRejected(req.getConversationId(), eventRejection.get());
            throw admissionError(eventRejection.get());
        }
        if (!admissionGate.tryAcquire()) {
            markDeterministicNonExecution(round);
            String businessCode = admissionCoordinator.classifyPoolExhaustion();
            logRejected(req.getConversationId(), businessCode);
            throw admissionError(businessCode);
        }
        return false;
    }

    private void notifyAdmittedIfNeeded(A2AMessageContext msgCtx, ServeRequest req, boolean hasExecutionTicket) {
        if (hasExecutionTicket) {
            return;
        }
        if (admissionGate != null) {
            log.info("[CONCURRENCY] task_admitted taskId={} conversationId={} currentActive={} "
                    + "maxConcurrent={}", msgCtx.getTaskId(), req.getConversationId(),
                    admissionGate.currentCount(), admissionGate.limit());
        }
        // Inside the try so a throwing listener still reaches the finally-side round completion;
        // the release itself belongs to the coordinator (consequence-landed), not to this block.
        if (admissionGate != null && admissionListener != null) {
            admissionListener.onAdmitted(msgCtx.getTaskId(), req.getConversationId());
        }
    }

    private boolean releaseRejectedRound(boolean hasExecutionTicket,
            Optional<AdmissionReleaseCoordinator.ReleaseLease> roundLease, AdmissionScope scope) {
        boolean isLeaseOwned = !hasExecutionTicket && admissionCoordinator != null;
        if (isLeaseOwned) {
            roundLease.ifPresent(admissionCoordinator::releaseImmediately);
            return false;
        }
        if (scope != null && scope.isAdopted()) {
            scope.releaseBeforeStart();
            return false;
        }
        return true;
    }

    private void completeOwnedRound(boolean hasExecutionTicket,
            Optional<AdmissionReleaseCoordinator.ReleaseLease> roundLease, AdmissionScope scope) {
        boolean isLeaseOwned = !hasExecutionTicket && admissionCoordinator != null;
        if (isLeaseOwned) {
            roundLease.ifPresent(admissionCoordinator::completeRound);
            return;
        }
        if (scope != null && scope.isAdopted()) {
            scope.completeRound();
        }
    }

    private void logRejected(String conversationId, String businessCode) {
        log.warn("[CONCURRENCY] task_rejected conversationId={} currentActive={} maxConcurrent={} " + "businessCode={}",
                conversationId, admissionGate.currentCount(), admissionGate.limit(), businessCode);
    }

    private static A2AError admissionError(String businessCode) {
        return new A2AError(A2AErrorCodes.INTERNAL.code(), ADMISSION_REJECTED_MESSAGE,
                Map.of("businessCode", businessCode));
    }

    /**
     * Adopts a permit already acquired by the transport entry point (e.g.
     * {@code A2aJsonRpcController}), if any. The state-map removal is atomic, so
     * ownership transfers exactly once: when this method returns {@code true},
     * the round lease registered by the executor owns the release lifecycle —
     * the coordinator releases on consequence landing (or TTL) — and the
     * transport must not compensate-release after adoption.
     *
     * @param ctx the request context carrying the (possibly null) call context
     * @return {@code true} when a pre-acquired permit was adopted
     */
    private static boolean consumePreAcquiredAdmission(RequestContext ctx) {
        if (ctx.getCallContext() == null) {
            return false;
        }
        return ctx.getCallContext().getState().remove(PRE_ACQUIRED_ADMISSION_KEY) != null;
    }

    private void executeAdmitted(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter,
            InputRound round) {
        round.hasStarted = true;
        log.info("A2A execute START taskId={} contextId={} conversationId={} resume={} stream={}", msgCtx.getTaskId(),
                msgCtx.getContextId(), req.getConversationId(), !round.isNewTask, req.isStream());

        FutureTask<Void> execution = new FutureTask<>(() -> {
            runAdmittedRound(ctx, msgCtx, req, emitter, round);
            return null;
        });
        execution.run();
        try {
            execution.get();
        } catch (InterruptedException failure) {
            throw new IllegalStateException("A2A execution interrupted", failure);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof AsyncRejectedError error) {
                throw error;
            }
            if (cause instanceof A2AError a2aError && isRecoverableAdmissionError(a2aError)) {
                throw a2aError;
            }
            if (cause instanceof Error error) {
                String reason = error instanceof LinkageError
                        ? "class linkage or initialization error; check effective POM and dependency tree "
                                + "for version conflicts"
                        : "error";
                log.error("A2A agent execution failed due to {} taskId={} contextId={} conversationId={}", reason,
                        msgCtx.getTaskId(), msgCtx.getContextId(), req.getConversationId(), error);
                throw error;
            }
            RuntimeException runtimeFailure = cause instanceof RuntimeException runtimeException
                    ? runtimeException
                    : new IllegalStateException("Unexpected A2A execution failure", cause);
            if (round.admissionScope != null && !round.admissionScope.isStarted()
                    && (round.admissionScope.hasExecutionSignal() || round.admissionScope.hasExecutionTicket())) {
                log.warn("Agent start failed before first confirmation contextId={}", ctx.getContextId(),
                        runtimeFailure);
                A2AAgentExecutor.<RuntimeException>rethrowUnchecked(runtimeFailure);
                return;
            }
            log.error("Agent execution failed for contextId={}", ctx.getContextId(), runtimeFailure);
            round.isWaiting = false;
            failAndDrain(emitter, msgCtx, runtimeFailure);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrowUnchecked(Throwable failure) throws T {
        throw (T) failure;
    }

    private static boolean isRecoverableAdmissionError(A2AError error) {
        if (error == null || error.getDetails() == null) {
            return false;
        }
        String businessCode = String.valueOf(error.getDetails().get("businessCode"));
        return "ADMISSION_TAKEOVER_FAILED".equals(businessCode)
                || TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED.equals(businessCode)
                || TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED.equals(businessCode)
                || TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE.equals(businessCode)
                || "CONVERSATION_BUSY".equals(businessCode);
    }

    private void runAdmittedRound(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req,
            AgentEmitter emitter, InputRound round) {
        if (round.isNewTask) {
            emitter.submit(msgCtx.getA2aMessage());
        }
        recordDeferredInput(round.lease, emitter, msgCtx);
        if (asyncHooks != null && isAsyncDelegationEnabled && round.kind.isAsyncControlled()) {
            startAsyncRound(ctx, msgCtx, req, emitter, round);
        } else {
            startWithAdmission(msgCtx, req, round, emitter);
        }
        if (req.isStream()) {
            executeStreaming(msgCtx, ctx, req, emitter, round);
        } else {
            executeQuery(msgCtx, ctx, req, emitter, round);
        }
    }

    private void startAsyncRound(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req,
            AgentEmitter emitter, InputRound round) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null) {
            startWithAdmission(msgCtx, req, round, emitter);
            return;
        }
        try (var permit = hooks.parentGate().acquire(round.parentTaskId)) {
            Optional<AsyncRoundSnapshot> snapshotOpt = hooks.roundSnapshot(round.parentTaskId);
            String rejectCode = asyncValidationRejectCode(snapshotOpt.orElse(null), req,
                    new AsyncValidationContext(round.kind, round.batchId, round.requestRoundToken, ctx.getTask()));
            if (!rejectCode.isEmpty()) {
                markDeterministicNonExecution(round);
                throw asyncRejected(rejectCode);
            }
            AdmissionScope scope = round.admissionScope;
            boolean isTicketAdopted = false;
            if (scope != null && !scope.isStarted() && !scope.isAdopted() && scope.hasExecutionTicket()) {
                // Adopt the pre-start execution ticket before persisting a new round token: if takeover
                // fails, the persisted shadow still describes the resumable pre-claim state.
                adoptTicketBeforeStart(msgCtx, req, round);
                isTicketAdopted = true;
            }
            try {
                Optional<String> token = hooks.beginExecutionRound(round.parentTaskId, round.batchId);
                if (token.isEmpty()) {
                    markDeterministicNonExecution(round);
                    throw asyncRejected("REMOTE_BATCH_PARENT_MISMATCH");
                }
                round.roundToken = token.get();
                Map<String, Object> metadata = req.getMetadata() == null ? new LinkedHashMap<>()
                        : new LinkedHashMap<>(req.getMetadata());
                metadata.put(ROUND_TOKEN, round.roundToken);
                req.setMetadata(metadata);
            } catch (RuntimeException | Error failure) {
                if (isTicketAdopted && scope != null) {
                    scope.releaseBeforeStart();
                }
                throw failure;
            }
            startWithAdmission(msgCtx, req, round, emitter);
        }
    }

    private void startWithAdmission(A2AMessageContext msgCtx, ServeRequest req, InputRound round,
            AgentEmitter emitter) {
        AdmissionScope scope = round.admissionScope;
        if (scope != null && !scope.isStarted() && !scope.isAdopted() && scope.hasExecutionTicket()) {
            adoptTicketBeforeStart(msgCtx, req, round);
        }
        boolean isTicketAdopted = scope != null && scope.isAdopted();
        try {
            // Admission callbacks that may fail run before WORKING is published; once WORKING
            // has landed, a deferred recovery could no longer observe the parent as resumable.
            if (scope != null && !scope.isStarted() && isTicketAdopted) {
                if (admissionGate != null) {
                    log.info("[CONCURRENCY] task_admitted taskId={} conversationId={} currentActive={} "
                            + "maxConcurrent={}", msgCtx.getTaskId(), req.getConversationId(),
                            admissionGate.currentCount(), admissionGate.limit());
                }
                if (admissionGate != null && admissionListener != null) {
                    admissionListener.onAdmitted(msgCtx.getTaskId(), req.getConversationId());
                }
            }
            emitter.startWork();
            if (scope != null && !scope.isStarted()) {
                scope.markStarted();
            }
        } catch (RuntimeException | Error failure) {
            if (isTicketAdopted) {
                scope.releaseBeforeStart();
            }
            throw failure;
        }
    }

    private static void markDeterministicNonExecution(InputRound round) {
        if (round != null && round.admissionScope != null) {
            round.admissionScope.markDeterministicNonExecution();
        }
    }

    private void adoptTicketBeforeStart(A2AMessageContext msgCtx, ServeRequest req, InputRound round) {
        AdmissionScope scope = round.admissionScope;
        String attemptId = !round.roundToken.isBlank() ? round.roundToken
                : !round.batchId.isBlank() ? round.batchId : msgCtx.getTaskId();
        Optional<TaskAdmissionRuntime.ExecutionAdmission> admission = admissionRuntime == null
                ? Optional.empty()
                : admissionRuntime.takeover(scope.executionTicket(), new TaskAdmissionRuntime.ExecutionIdentity(
                        msgCtx.getTaskId(), req.getConversationId(), attemptId), admissionListener);
        if (admission.isEmpty()) {
            throw new A2AError(A2AErrorCodes.INTERNAL.code(), "Agent Runtime is temporarily unavailable",
                    Map.of("businessCode", "ADMISSION_TAKEOVER_FAILED"));
        }
        scope.adopt(admission.get());
    }

    private static A2AError asyncRejected(String businessCode) {
        return new AsyncRejectedError(businessCode);
    }

    private static final class AsyncRejectedError extends A2AError {
        private AsyncRejectedError(String businessCode) {
            super(A2AErrorCodes.INTERNAL.code(), "Remote batch request is not executable",
                    Map.of("businessCode", businessCode == null || businessCode.isBlank()
                            ? "REMOTE_BATCH_NOT_READY" : businessCode));
        }
    }

    private RequestClassification classifyRequest(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null || !isAsyncDelegationEnabled) {
            return RequestClassification.normal();
        }
        Map<String, Object> metadata = req.getMetadata() == null ? Map.of() : req.getMetadata();
        String parentTaskId = firstNonBlank(stringValue(metadata.get(PARENT_TASK_ID)), msgCtx.getTaskId());
        if (parentTaskId.isBlank()) {
            return RequestClassification.normal();
        }
        String preClaimed = stringValue(metadata.get(PRE_CLAIMED));
        String roundToken = stringValue(metadata.get(ROUND_TOKEN));
        String batchId = stringValue(metadata.get(REMOTE_BATCH_ID));
        Optional<AsyncRoundSnapshot> snapshotOpt = readRoundSnapshot(hooks, parentTaskId);
        if (!preClaimed.isBlank() || !roundToken.isBlank()) {
            String effectiveBatch = !preClaimed.isBlank() ? preClaimed : batchId;
            if (effectiveBatch.isBlank() || (!batchId.isBlank() && !batchId.equals(effectiveBatch))) {
                return RequestClassification.reject("REMOTE_BATCH_PARENT_MISMATCH");
            }
            String rejectCode = asyncValidationRejectCode(snapshotOpt.orElse(null), req,
                    new AsyncValidationContext(RequestKind.CONTROLLED_CONTINUATION, effectiveBatch, roundToken,
                            ctx.getTask()));
            if (!rejectCode.isEmpty()) {
                return RequestClassification.reject(rejectCode);
            }
            return new RequestClassification(RequestKind.CONTROLLED_CONTINUATION, parentTaskId, effectiveBatch,
                    roundToken, "");
        }
        Map<?, ?> requestInterrupt = metadata.get(INTERRUPT) instanceof Map<?, ?> map ? map : null;
        if (isPureWaitInterrupt(requestInterrupt)) {
            return RequestClassification.reject("REMOTE_BATCH_WAITING_REMOTE");
        }
        if (snapshotOpt.isPresent() && snapshotOpt.get().isAsyncDelegation()) {
            return classifyAsyncSnapshot(snapshotOpt.get(), req, ctx, parentTaskId, metadata)
                    .orElseGet(RequestClassification::normal);
        }
        return RequestClassification.normal();
    }

    private static Optional<AsyncRoundSnapshot> readRoundSnapshot(AsyncRuntimeHooks hooks, String parentTaskId) {
        try {
            return hooks.roundSnapshot(parentTaskId);
        } catch (A2AError | IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException ex) {
            return Optional.empty();
        }
    }

    private Optional<RequestClassification> classifyAsyncSnapshot(AsyncRoundSnapshot snapshot, ServeRequest req,
            RequestContext ctx, String parentTaskId, Map<String, Object> metadata) {
        Map<String, String> targeted = targetedInputs(metadata);
        if (!targeted.isEmpty()) {
            String rejectCode = asyncValidationRejectCode(snapshot, req,
                    new AsyncValidationContext(RequestKind.MEMBER_INPUT_ANSWER, snapshot.batchId(),
                            snapshot.executionRoundId(), ctx.getTask()));
            if (!rejectCode.isEmpty()) {
                return Optional.of(RequestClassification.reject(rejectCode));
            }
            return Optional.of(new RequestClassification(RequestKind.MEMBER_INPUT_ANSWER, parentTaskId,
                    snapshot.batchId(), snapshot.executionRoundId(), ""));
        }
        if ("WAITING_REMOTE".equals(snapshot.state())) {
            return Optional.of(RequestClassification.reject("REMOTE_BATCH_WAITING_REMOTE"));
        }
        if ("WAITING_INPUT".equals(snapshot.state())) {
            return Optional.of(RequestClassification.reject("REMOTE_TOOL_INPUT_TARGET_REQUIRED"));
        }
        if ("READY_TO_RESUME".equals(snapshot.state()) || "RESUMING".equals(snapshot.state())) {
            return Optional.of(RequestClassification.reject("REMOTE_BATCH_NOT_READY"));
        }
        return Optional.empty();
    }

    private String asyncValidationRejectCode(AsyncRoundSnapshot snapshot, ServeRequest req,
            AsyncValidationContext validation) {
        if (snapshot == null || !snapshot.isAsyncDelegation()
                || !validation.batchId().equals(snapshot.batchId())) {
            return "REMOTE_BATCH_PARENT_MISMATCH";
        }
        if (validation.kind() == RequestKind.CONTROLLED_CONTINUATION) {
            AsyncRuntimeHooks hooks = asyncHooks;
            boolean isPreClaimed = hooks != null && hooks.isPreClaimedResume(req, validation.batchId());
            String rejectCode = RemoteAsyncDelegationSink.asyncContinuationRejectCode(snapshot, validation.batchId(),
                    validation.requestedRoundToken(), isPreClaimed,
                    RemoteAsyncDelegationSink.parentTaskMatchesBatch(validation.parentTask(),
                            validation.batchId()));
            if (!rejectCode.isEmpty()) {
                return rejectCode;
            }
            if (!"READY_TO_RESUME".equals(snapshot.state()) && !"RESUMING".equals(snapshot.state())) {
                return "REMOTE_BATCH_NOT_READY";
            }
            return "";
        }
        if (!"WAITING_INPUT".equals(snapshot.state())) {
            return "REMOTE_TOOL_INPUT_STATE_CONFLICT";
        }
        Map<String, String> targeted = targetedInputs(req.getMetadata() == null ? Map.of() : req.getMetadata());
        if (targeted.isEmpty()) {
            return "REMOTE_TOOL_INPUT_TARGET_REQUIRED";
        }
        return RemoteAsyncDelegationSink.targetedMemberRejectCode(snapshot, targeted.keySet(),
                toolCallId -> requestCorrelation(req, validation.parentTask(), toolCallId), true);
    }

    private static Map<String, String> targetedInputs(Map<String, Object> metadata) {
        Object raw = metadata.get(REMOTE_TOOL_INPUTS);
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        Map<String, String> inputs = new LinkedHashMap<>();
        map.keySet().forEach(key -> inputs.put(String.valueOf(key), ""));
        return inputs;
    }

    private static String requestCorrelation(ServeRequest req, Task parentTask, String toolCallId) {
        String explicit = req.getMetadata() == null ? "" : stringValue(req.getMetadata().get(CORRELATION_METADATA));
        if (!explicit.isBlank()) {
            return explicit;
        }
        String fromRequest = req.getMetadata() == null ? ""
                : correlationFromInterrupt(req.getMetadata().get(INTERRUPT), toolCallId);
        if (!fromRequest.isBlank()) {
            return fromRequest;
        }
        if (parentTask != null && parentTask.status() != null && parentTask.status().message() != null
                && parentTask.status().message().metadata() != null) {
            return correlationFromInterrupt(parentTask.status().message().metadata().get(INTERRUPT), toolCallId);
        }
        return "";
    }

    private static String correlationFromInterrupt(Object rawInterrupt, String toolCallId) {
        if (!(rawInterrupt instanceof Map<?, ?> interrupt)) {
            return "";
        }
        String direct = correlationFromEntry(interrupt, toolCallId);
        if (!direct.isBlank()) {
            return direct;
        }
        if (!(interrupt.get("items") instanceof List<?> items)) {
            return "";
        }
        return correlationFromItems(items, toolCallId);
    }

    private static String correlationFromItems(List<?> items, String toolCallId) {
        for (Object item : items) {
            if (item instanceof Map<?, ?> itemMap) {
                String correlation = correlationFromEntry(itemMap, toolCallId);
                if (!correlation.isBlank()) {
                    return correlation;
                }
            }
        }
        return "";
    }

    private static String correlationFromEntry(Map<?, ?> entry, String toolCallId) {
        if (!toolCallId.equals(stringValue(entry.get("toolCallId")))) {
            return "";
        }
        return stringValue(entry.get("correlationId"));
    }

    private static boolean isPureWaitInterrupt(Map<?, ?> interrupt) {
        if (interrupt == null) {
            return false;
        }
        String state = stringValue(interrupt.get("state"));
        return WAITING_REMOTE_STATE.equals(state) || "WAITING_REMOTE".equals(state)
                || "DELEGATION_PENDING".equals(state) || "BUS_PENDING".equals(state);
    }

    private boolean isAsyncRound(InputRound round) {
        return asyncHooks != null && isAsyncDelegationEnabled && round != null && !round.roundToken.isBlank();
    }

    private void adoptAsyncWaitingRound(InputRound round, A2AMessageContext msgCtx) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null || !isAsyncDelegationEnabled || round == null) {
            return;
        }
        String parentTaskId = !round.parentTaskId.isBlank() ? round.parentTaskId : msgCtx.getTaskId();
        if (parentTaskId.isBlank()) {
            return;
        }
        try {
            hooks.roundSnapshot(parentTaskId).ifPresent(snapshot -> {
                if (snapshot.isAsyncDelegation() && !snapshot.batchId().isBlank()
                        && (!snapshot.batchId().equals(round.batchId) || round.roundToken.isBlank()
                                || !snapshot.executionRoundId().equals(round.roundToken))) {
                    round.parentTaskId = parentTaskId;
                    round.batchId = snapshot.batchId();
                    round.roundToken = snapshot.executionRoundId();
                }
            });
        } catch (A2AError | IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException ex) {
            log.warn("Failed to adopt async waiting round taskId={}", parentTaskId, ex);
        }
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }

    private void executeStreaming(A2AMessageContext msgCtx, RequestContext ctx, ServeRequest req, AgentEmitter emitter,
            InputRound round) {
        StreamingState state = new StreamingState(msgCtx, emitter, inputScope(req), round);
        activeCancellations.put(ctx.getContextId(), state.cancelled);
        try {
            ServeRequest current = req;
            while (true) {
                RoundObserver observer = new RoundObserver(streamingObserver(state));
                orchestrator.streamQuery(current, observer);
                Optional<ServeRequest> next = finishInputRound(round, current, observer.interrupt);
                if (next.isPresent()) {
                    state.history.finish(emitter, null);
                    recordDeferredRound(next.get(), round.lease, emitter, msgCtx, round);
                    current = next.get();
                    continue;
                }
                observer.flush();
                break;
            }
        } finally {
            activeCancellations.remove(ctx.getContextId());
        }
    }

    private QueryStreamObserver streamingObserver(StreamingState state) {
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (!state.completed.get() && !state.cancelled.get()) {
                    handleStreamingChunk(chunk, state);
                }
            }

            @Override
            public void onComplete() {
                finishStreaming(state, null);
            }

            @Override
            public void onComplete(QueryResponse response) {
                finishStreaming(state, response);
            }

            @Override
            public void onError(Throwable error) {
                failStreaming(state, error);
            }

            @Override
            public boolean isCancelled() {
                return state.cancelled.get();
            }
        };
    }

    private static void finishStreaming(StreamingState state, QueryResponse response) {
        if (!state.completed.compareAndSet(false, true)) {
            return;
        }
        if (state.interrupted.get()) {
            log.info("A2A stream ended after interrupt (COMPLETED suppressed) taskId={}", state.msgCtx.getTaskId());
            return;
        }
        if (state.failed.get()) {
            log.info("A2A stream ended after failure (COMPLETED suppressed) taskId={}", state.msgCtx.getTaskId());
            return;
        }
        if (!state.cancelled.get()) {
            log.info("A2A stream complete taskId={}", state.msgCtx.getTaskId());
            state.history.finish(state.emitter, response);
            completeAndDrain(state.emitter, state.msgCtx.getTaskId(), response);
            return;
        }
        log.debug("A2A stream cancelled before completion taskId={}", state.msgCtx.getTaskId());
    }

    private void failStreaming(StreamingState state, Throwable error) {
        if (state.decided()) {
            return;
        }
        if (!state.completed.compareAndSet(false, true)) {
            return;
        }
        log.error("A2A agent stream error taskId={} contextId={}", state.msgCtx.getTaskId(),
                state.msgCtx.getContextId(), error);
        if (state.failed.compareAndSet(false, true)) {
            failAndDrain(state.emitter, state.msgCtx, error);
        }
    }

    private void handleStreamingChunk(QueryChunk chunk, StreamingState state) {
        if (state.decided()) {
            return;
        }
        if (QueryChunk.TYPE_CANCEL.equals(chunk.getType())) {
            log.info("A2A cancel requested by the execution side taskId={} contextId={} reason={}",
                    state.msgCtx.getTaskId(), state.msgCtx.getContextId(), cancelReason(chunk.getData()));
            state.cancelled.set(true);
            cancelTask(state.msgCtx, state.emitter);
            return;
        }
        if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            state.failed.set(true);
            failAndDrain(state.emitter, state.msgCtx, streamChunkFailure(chunk));
            return;
        }
        if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
            log.info("A2A interrupt detected taskId={} contextId={} message={}", state.msgCtx.getTaskId(),
                    state.msgCtx.getContextId(), chunk.getData() instanceof Map<?, ?> map ? map.get("message") : null);
            state.history.finish(state.emitter, null);
            adoptAsyncWaitingRound(state.round, state.msgCtx);
            state.round.isWaiting = true;
            prepareWaitingRound(state.round, state.msgCtx);
            if (chunk.getData() instanceof Map<?, ?> interruptData) {
                state.emitter.requiresInput(
                        statusMessage(interruptData, state.scope, state.msgCtx.getTaskId(), state.round));
            } else {
                state.emitter.requiresInput();
            }
            closeEventQueue(state.emitter, state.msgCtx.getTaskId());
            state.interrupted.set(true);
            return;
        }
        if (QueryChunk.TYPE_REMOTE_AGENT_OUTPUT.equals(chunk.getType())
                && chunk.getData() instanceof TaskArtifactUpdateEvent update) {
            state.emitter.emitEvent(new TaskArtifactUpdateEvent(state.msgCtx.getTaskId(), update.artifact(),
                    state.msgCtx.getContextId(), update.append(), update.lastChunk(), update.metadata()));
            return;
        }
        List<Part<?>> parts = chunkMapper.toParts(chunk);
        boolean isTerminal = chunkMapper.isTerminalResult(chunk);
        state.history.accept(parts, isTerminal);
        if (!parts.isEmpty()) {
            if (isTerminal) {
                state.emitter.addArtifact(parts, null, null, Map.of(A2aPartContent.TERMINAL_RESULT_METADATA, true));
            } else {
                state.emitter.addArtifact(parts);
            }
        }
    }

    private static final class StreamingState {
        private final A2AMessageContext msgCtx;
        private final AgentEmitter emitter;
        private final A2ADeferredInputQueue.Scope scope;
        private final InputRound round;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean interrupted = new AtomicBoolean(false);
        private final AtomicBoolean failed = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final A2AReplyHistory history = new A2AReplyHistory();

        private StreamingState(A2AMessageContext msgCtx, AgentEmitter emitter, A2ADeferredInputQueue.Scope scope,
                InputRound round) {
            this.msgCtx = msgCtx;
            this.emitter = emitter;
            this.scope = scope;
            this.round = round;
        }

        private boolean decided() {
            return interrupted.get() || failed.get() || cancelled.get() || completed.get();
        }
    }

    private static RuntimeException streamChunkFailure(QueryChunk chunk) {
        Object data = chunk.getData();
        Optional<String> businessMessage = AgentCoreEnvelopeText.businessText(data);
        String message = businessMessage.orElseGet(() -> {
            if (data instanceof Map<?, ?> map && map.get("error") != null) {
                return String.valueOf(map.get("error"));
            }
            if (data instanceof String text && !text.isBlank()) {
                return text;
            }
            return "Agent streaming execution failed";
        });
        Optional<AgentFailureDescriptor> descriptor = failureDescriptor(data);
        if (descriptor.isPresent()) {
            return new AgentExecutionException(message, descriptor.get(), null);
        }
        return new IllegalStateException(message);
    }

    private void executeQuery(A2AMessageContext msgCtx, RequestContext ctx, ServeRequest req, AgentEmitter emitter,
            InputRound round) {
        ServeRequest current = req;
        while (true) {
            QueryResponse response = orchestrator.query(current);
            Map<?, ?> interrupt = response.getResult() instanceof Map<?, ?> result
                    && result.get(INTERRUPT) instanceof Map<?, ?> value ? value : null;
            if (interrupt != null) {
                recordInterruptedReply(emitter, response, interrupt);
            }
            Optional<ServeRequest> next = finishInputRound(round, current, interrupt);
            if (next.isEmpty()) {
                finishQuery(msgCtx, req, emitter, response, round);
                return;
            }
            recordDeferredRound(next.get(), round.lease, emitter, msgCtx, round);
            current = next.get();
        }
    }

    private void finishQuery(A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter, QueryResponse response,
            InputRound round) {
        if (response.getResult() instanceof Map<?, ?> cancelResult && cancelResult.containsKey(CANCEL)) {
            log.info("A2A cancel requested by the execution side taskId={} contextId={} reason={}", msgCtx.getTaskId(),
                    msgCtx.getContextId(), cancelReason(cancelResult.get(CANCEL)));
            cancelTask(msgCtx, emitter);
            return;
        }
        if (response.getResult() instanceof Map<?, ?> result
                && result.get(INTERRUPT) instanceof Map<?, ?> interruptData) {
            log.info("A2A query interrupt detected taskId={} contextId={}", msgCtx.getTaskId(), msgCtx.getContextId());
            adoptAsyncWaitingRound(round, msgCtx);
            round.isWaiting = true;
            prepareWaitingRound(round, msgCtx);
            emitter.requiresInput(statusMessage(interruptData, inputScope(req), msgCtx.getTaskId(), round));
            closeEventQueue(emitter, msgCtx.getTaskId());
            return;
        }
        if (response.getResult() instanceof Map<?, ?> result) {
            Object content = result.get("content");
            if (content != null) {
                emitter.addArtifact(List.of(new TextPart(String.valueOf(content))), null, null,
                        Map.of(A2aPartContent.TERMINAL_RESULT_METADATA, true));
            }
        }
        new A2AReplyHistory().finish(emitter, response);
        completeAndDrain(emitter, msgCtx.getTaskId(), response);
    }

    private static void recordInterruptedReply(AgentEmitter emitter, QueryResponse response, Map<?, ?> interrupt) {
        if (response.getResult() instanceof Map<?, ?> result && result.containsKey(CANCEL)) {
            return;
        }
        String question = interrupt.get("message") instanceof String text && !text.isBlank() ? text : "Input required";

        // Some orchestrators project the input prompt into content; its status message already records it.
        AgentCoreEnvelopeText.businessText(response.getResult()).filter(reply -> !question.equals(reply))
                .ifPresent(reply -> new A2AReplyHistory().finish(emitter, response));
    }

    private void recordDeferredRound(ServeRequest request, A2ADeferredInputQueue.Lease lease,
            AgentEmitter emitter, A2AMessageContext context, InputRound round) {
        if (request.getMetadata().get(INTERRUPT) instanceof Map<?, ?> interrupt) {
            emitter.updateStatus(TaskState.TASK_STATE_WORKING,
                    statusMessage(interrupt, inputScope(request), context.getTaskId(), round));
        }
        recordDeferredInput(lease, emitter, context);
        emitter.startWork();
    }

    private static void recordDeferredInput(A2ADeferredInputQueue.Lease lease, AgentEmitter emitter,
            A2AMessageContext context) {
        lease.messageId().ifPresent(messageId -> {
            ServeRequest request = lease.input();
            List<Part<?>> parts = A2aJsonRpcParamsParser.toSdkParts(request.lastUserParts());
            if (parts.isEmpty()) {
                parts = List.of(new TextPart(request.lastUserQuery()));
            }
            Message message = Message.builder().messageId(messageId).taskId(context.getTaskId())
                    .contextId(context.getContextId()).role(Message.Role.ROLE_USER).parts(parts)
                    .metadata(request.lastUserMessageMetadata()).build();
            emitter.updateStatus(TaskState.TASK_STATE_WORKING, message);
        });
    }

    private static A2ADeferredInputQueue.Scope inputScope(ServeRequest request) {
        return new A2ADeferredInputQueue.Scope(request.getTenantId() == null ? "" : request.getTenantId(),
                request.getSpaceId() == null || request.getSpaceId().isBlank() ? "default" : request.getSpaceId(),
                "local",
                request.getUserId() == null || request.getUserId().isBlank() ? "anonymous" : request.getUserId(),
                request.getConversationId());
    }

    private Optional<ServeRequest> finishInputRound(InputRound round, ServeRequest current, Map<?, ?> interrupt) {
        round.isWaiting = interrupt != null;
        var next = interrupt == null
                ? Optional.<A2ADeferredInputQueue.Lease>empty()
                : deferredInputs.advance(round.lease);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        round.lease = next.get();
        ServeRequest request = next.get().input();
        request.setStream(current.isStream());
        Map<String, Object> metadata = new LinkedHashMap<>(request.getMetadata());
        if (current.getMetadata().containsKey("runtime.parentTaskId")) {
            metadata.put("runtime.parentTaskId", current.getMetadata().get("runtime.parentTaskId"));
        }
        metadata.put(INTERRUPT, interrupt);
        request.setMetadata(metadata);
        return Optional.of(request);
    }

    private void releaseInputRound(InputRound round, ServeRequest request) {
        // Output projection/draining has finished before the idle slot becomes observable.
        boolean hasPendingInput = deferredInputs.release(round.lease, !round.isWaiting);
        WaitingRound waiting = round.waitingRound;
        if (waiting != null) {
            synchronized (waiting) {
                waiting.isReleased = true;
            }
            maybeExitWaitingRound(waiting);
        }
        if (hasPendingInput) {
            deferredDispatch.accept(request);
        }
    }

    private void prepareWaitingRound(InputRound round, A2AMessageContext msgCtx) {
        if (!isAsyncRound(round) || !round.isWaiting) {
            return;
        }
        String taskId = msgCtx.getTaskId();
        round.taskId = taskId;
        WaitingRound waiting = new WaitingRound(round, taskId, round.parentTaskId, round.batchId, round.roundToken);
        round.waitingRound = waiting;
        waitingRounds.put(waitingKey(taskId, round.roundToken), waiting);
    }

    private static String waitingKey(String taskId, String roundToken) {
        return taskId + ":" + roundToken;
    }

    /**
     * Marks the waiting round associated with a processed INPUT_REQUIRED event as persisted and
     * triggers the round-exit hook when the round can be released. The round is located by task id
     * and the batch id carried by the event status message (either {@code _interrupt.batchId} or
     * the top-level {@code batchId}); when no batch id is present the task id must identify a
     * unique waiting round.
     *
     * @param taskId the A2A task identifier
     * @param event the status update event carrying the batch identifier
     * @return {@code true} when the waiting round was marked processed; {@code false} otherwise
     */
    public boolean onWaitingEventProcessed(String taskId, TaskStatusUpdateEvent event) {
        if (taskId == null || event == null || event.status() == null || event.status().message() == null
                || event.status().message().metadata() == null) {
            return false;
        }
        Optional<WaitingRound> found = findWaitingRound(taskId, eventBatchId(event.status().message().metadata()));
        if (found.isEmpty()) {
            return false;
        }
        WaitingRound waiting = found.get();
        String token = waiting.round.roundToken;
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null) {
            return false;
        }
        boolean isMarked;
        try {
            isMarked = hooks.markWaitingPersisted(waiting.parentTaskId, waiting.batchId, token);
        } catch (A2AError | IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException ex) {
            log.warn("markWaitingPersisted callback failed taskId={} batchId={}", waiting.parentTaskId,
                    waiting.batchId, ex);
            // Keep the waiting round so a later INPUT_REQUIRED event (or release pass) can retry the
            // transient persistence failure instead of stranding the round without an exit notification.
            return false;
        }
        if (!isMarked) {
            log.warn("markWaitingPersisted rejected taskId={} batchId={}", waiting.parentTaskId, waiting.batchId);
            waitingRounds.remove(waitingKey(waiting.taskId, token), waiting);
            return false;
        }
        synchronized (waiting) {
            waiting.isProcessed = true;
        }
        maybeExitWaitingRound(waiting);
        return true;
    }

    private static String eventBatchId(Map<String, Object> metadata) {
        if (metadata.get(INTERRUPT) instanceof Map<?, ?> interrupt) {
            String batchId = stringValue(interrupt.get(BATCH_ID));
            if (!batchId.isBlank()) {
                return batchId;
            }
        }
        return stringValue(metadata.get(BATCH_ID));
    }

    private Optional<WaitingRound> findWaitingRound(String taskId, String batchId) {
        WaitingRound match = null;
        for (WaitingRound waiting : waitingRounds.values()) {
            if (!waiting.taskId.equals(taskId) || (!batchId.isBlank() && !waiting.batchId.equals(batchId))) {
                continue;
            }
            if (match != null) {
                return Optional.empty();
            }
            match = waiting;
        }
        return Optional.ofNullable(match);
    }

    private void maybeExitWaitingRound(WaitingRound waiting) {
        if (waiting == null) {
            return;
        }
        synchronized (waiting) {
            if (waiting.isExitNotified || waiting.isExitInProgress || !waiting.isProcessed || !waiting.isReleased) {
                return;
            }
            waiting.isExitInProgress = true;
        }
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null) {
            synchronized (waiting) {
                waiting.isExitInProgress = false;
            }
            return;
        }
        try {
            hooks.markRoundExited(waiting.parentTaskId, waiting.batchId, waiting.roundToken);
        } catch (A2AError | IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException ex) {
            log.warn("markRoundExited callback failed taskId={} batchId={}", waiting.parentTaskId, waiting.batchId,
                    ex);
            synchronized (waiting) {
                waiting.isExitInProgress = false;
            }
            return;
        }
        synchronized (waiting) {
            waiting.isExitInProgress = false;
            waiting.isExitNotified = true;
        }
        waitingRounds.remove(waitingKey(waiting.taskId, waiting.roundToken), waiting);
    }

    private static final class WaitingRound {
        private final InputRound round;
        private final String taskId;
        private final String parentTaskId;
        private final String batchId;
        private final String roundToken;
        private volatile boolean isProcessed;
        private volatile boolean isReleased;
        private volatile boolean isExitInProgress;
        private volatile boolean isExitNotified;

        private WaitingRound(InputRound round, String taskId, String parentTaskId, String batchId,
                String roundToken) {
            this.round = round;
            this.taskId = taskId;
            this.parentTaskId = parentTaskId;
            this.batchId = batchId;
            this.roundToken = roundToken;
        }
    }

    private static final class AdmissionScope {
        private final ExecutionTicket executionTicket;
        private final RequestExecutionSignal executionSignal;
        private TaskAdmissionRuntime.ExecutionAdmission admission;
        private boolean hasStarted;
        private boolean isCleaned;
        private boolean isDeterministicNonExecution;

        private AdmissionScope(ExecutionTicket executionTicket, RequestExecutionSignal executionSignal) {
            this.executionTicket = executionTicket;
            this.executionSignal = executionSignal;
        }

        private static AdmissionScope take(TaskAdmissionRuntime runtime, RequestContext ctx) {
            if (ctx == null || ctx.getCallContext() == null) {
                return new AdmissionScope(null, null);
            }
            Optional<ExecutionTicket> ticket;
            Optional<RequestExecutionSignal> signal;
            if (runtime != null) {
                ticket = runtime.takeExecutionTicket(ctx.getCallContext());
                signal = runtime.takeExecutionSignal(ctx.getCallContext());
            } else {
                ticket = TaskAdmissionRuntime.takeExecutionTicketFromContext(ctx.getCallContext());
                signal = TaskAdmissionRuntime.takeExecutionSignalFromContext(ctx.getCallContext());
            }
            return new AdmissionScope(ticket.orElse(null), signal.orElse(null));
        }

        private boolean hasExecutionTicket() {
            return executionTicket != null;
        }

        private ExecutionTicket executionTicket() {
            return executionTicket;
        }

        private boolean isStarted() {
            return hasStarted;
        }

        private boolean isAdopted() {
            return admission != null;
        }

        private boolean hasExecutionSignal() {
            return executionSignal != null;
        }

        private void markDeterministicNonExecution() {
            this.isDeterministicNonExecution = true;
        }

        private void adopt(TaskAdmissionRuntime.ExecutionAdmission adopted) {
            this.admission = adopted;
        }

        private void markStarted() {
            this.hasStarted = true;
            if (executionSignal != null) {
                executionSignal.onStarted();
            }
        }

        private void completeRound() {
            if (admission != null) {
                admission.completeRound();
            }
        }

        private void releaseBeforeStart() {
            if (admission != null) {
                admission.releaseBeforeStart();
            }
        }

        private void cleanup() {
            if (isCleaned) {
                return;
            }
            isCleaned = true;
            if (admission == null && executionTicket != null) {
                executionTicket.abandonBeforeStart();
            }
            if (executionSignal != null && !hasStarted) {
                if (isDeterministicNonExecution) {
                    executionSignal.onDeterministicNonExecution();
                } else {
                    executionSignal.onStartFailed();
                }
            }
        }
    }

    private static final class InputRound {
        private final boolean isNewTask;
        private A2ADeferredInputQueue.Lease lease;
        private boolean isWaiting;
        private boolean hasStarted;
        private String parentTaskId = "";
        private String batchId = "";
        private String roundToken = "";
        private String requestRoundToken = "";
        private String taskId = "";
        private RequestKind kind = RequestKind.NORMAL;
        private WaitingRound waitingRound;
        private AdmissionScope admissionScope;

        private InputRound(A2ADeferredInputQueue.Lease lease, boolean isNewTask) {
            this.lease = lease;
            this.isNewTask = isNewTask;
        }
    }

    private enum RequestKind {
        NORMAL, CONTROLLED_CONTINUATION, MEMBER_INPUT_ANSWER, REJECT;

        private boolean isAsyncControlled() {
            return this == CONTROLLED_CONTINUATION || this == MEMBER_INPUT_ANSWER;
        }
    }

    private static final class RequestClassification {
        private final RequestKind kind;
        private final String parentTaskId;
        private final String batchId;
        private final String roundToken;
        private final String rejectCode;

        private RequestClassification(RequestKind kind, String parentTaskId, String batchId, String roundToken,
                String rejectCode) {
            this.kind = kind;
            this.parentTaskId = parentTaskId == null ? "" : parentTaskId;
            this.batchId = batchId == null ? "" : batchId;
            this.roundToken = roundToken == null ? "" : roundToken;
            this.rejectCode = rejectCode == null ? "" : rejectCode;
        }

        private static RequestClassification normal() {
            return new RequestClassification(RequestKind.NORMAL, "", "", "", "");
        }

        private static RequestClassification reject(String code) {
            return new RequestClassification(RequestKind.REJECT, "", "", "", code);
        }
    }

    private record AsyncValidationContext(RequestKind kind, String batchId, String requestedRoundToken,
            Task parentTask) {
    }

    /**
     * Holds only the terminal signal until the execution owner can choose the next queued input.
     */
    private static final class RoundObserver implements QueryStreamObserver {
        private final QueryStreamObserver downstream;
        private Map<?, ?> interrupt;
        private QueryChunk interruptChunk;
        private QueryResponse response;
        private boolean isComplete;
        private boolean hasFailed;

        private RoundObserver(QueryStreamObserver downstream) {
            this.downstream = downstream;
        }

        @Override
        public void onNext(QueryChunk chunk) {
            if (hasFailed || interruptChunk != null || isComplete) {
                return;
            }
            if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType()) && chunk.getData() instanceof Map<?, ?> data) {
                interrupt = data;
                interruptChunk = chunk;
            } else {
                downstream.onNext(chunk);
                if (QueryChunk.TYPE_ERROR.equals(chunk.getType()) || QueryChunk.TYPE_CANCEL.equals(chunk.getType())) {
                    hasFailed = true;
                    interrupt = null;
                }
            }
        }

        @Override
        public void onError(Throwable error) {
            if (hasFailed || interruptChunk != null || isComplete) {
                return;
            }
            hasFailed = true;
            interrupt = null;
            downstream.onError(error);
        }

        @Override
        public void onComplete() {
            isComplete = true;
        }

        @Override
        public void onComplete(QueryResponse value) {
            isComplete = true;
            response = value;
        }

        @Override
        public boolean isCancelled() {
            return downstream.isCancelled();
        }

        private void flush() {
            if (!hasFailed && interruptChunk != null) {
                downstream.onNext(interruptChunk);
            }
            if (isComplete) {
                if (response == null) {
                    downstream.onComplete();
                } else {
                    downstream.onComplete(response);
                }
            }
        }
    }

    /**
     * Moves the task to the canceled terminal state at the execution side's request.
     *
     * <p>The signal only declares intent; the state write stays on the runtime's own authoritative
     * path, so the single-lifecycle-writer invariant is unaffected.</p>
     *
     * @param msgCtx the message context
     * @param emitter the task event emitter
     */
    private void cancelTask(A2AMessageContext msgCtx, AgentEmitter emitter) {
        AtomicBoolean cancelled = activeCancellations.get(msgCtx.getContextId());
        if (cancelled != null) {
            cancelled.set(true);
        }
        orchestrator.cancelActive(msgCtx.getContextId());
        closeAsyncBatchState(msgCtx.getTaskId());
        emitter.cancel();
        closeEventQueue(emitter, msgCtx.getTaskId());
    }

    private void closeAsyncBatchState(String taskId) {
        if (orchestrator instanceof A2AEnabledServeOrchestrator a2aOrchestrator) {
            a2aOrchestrator.closeAsyncBatchForTask(taskId);
        }
    }

    /**
     * Extracts a human-readable reason from a cancel payload.
     *
     * <p>The payload is opaque to the runtime: a reason is used for logs and audit only, and an
     * unusable payload never rejects the signal.</p>
     *
     * @param data the cancel payload, may be null
     * @return the reason text, or an empty string
     */
    private static String cancelReason(Object data) {
        if (data instanceof String text) {
            return text;
        }
        if (data instanceof Map<?, ?> map && map.get("reason") != null) {
            return String.valueOf(map.get("reason"));
        }
        return "";
    }

    private static boolean hasResponseMetadata(QueryResponse response) {
        return response != null && response.getMetadata() != null && !response.getMetadata().isEmpty();
    }

    private static TaskStatusUpdateEvent completionEvent(AgentEmitter emitter, QueryResponse response) {
        return TaskStatusUpdateEvent.builder().taskId(emitter.getTaskId()).contextId(emitter.getContextId())
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                .metadata(Map.of(A2aPartContent.RESPONSE_METADATA, response.getMetadata())).build();
    }

    private Message statusMessage(Map<?, ?> interruptData, A2ADeferredInputQueue.Scope scope, String taskId,
            InputRound round) {
        boolean isPureWait = isPureWaitInterrupt(interruptData);
        String batchId = stringValue(interruptData.get(BATCH_ID));
        if (batchId.isBlank() && round != null) {
            batchId = round.batchId;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(INTERRUPT, interruptData);
        if (!isPureWait) {
            metadata.put(INPUT_SCOPE, scopeData(scope));
            metadata.put(INPUT_IDS, List.copyOf(deferredInputs.accepted(scope, taskId)));
        }
        if (!batchId.isBlank()) {
            metadata.put(BATCH_ID, batchId);
        }
        String message = interruptData.get("message") instanceof String text && !text.isBlank()
                ? text
                : "Input required";
        return Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart(message)))
                .metadata(metadata).build();
    }

    private static Optional<Map<?, ?>> findStoredInterrupt(Task task) {
        Optional<Message> statusMessage = Optional.ofNullable(task.status()).map(status -> status.message());
        if (statusMessage.isPresent()) {
            return statusMessage.flatMap(A2AAgentExecutor::interruptFrom);
        }

        List<Message> history = task.history();
        if (history == null) {
            return Optional.empty();
        }
        for (int index = history.size() - 1; index >= 0; index--) {
            Optional<Message> agentMessage = Optional.ofNullable(history.get(index))
                    .filter(message -> message.role() == Message.Role.ROLE_AGENT);
            if (agentMessage.isPresent()) {
                return agentMessage.flatMap(A2AAgentExecutor::interruptFrom);
            }
        }
        return Optional.empty();
    }

    private static Optional<Map<?, ?>> interruptFrom(Message message) {
        if (message == null || message.role() != Message.Role.ROLE_AGENT || message.metadata() == null
                || !(message.metadata().get(INTERRUPT) instanceof Map<?, ?> interruptData)) {
            return Optional.empty();
        }
        return Optional.of(interruptData);
    }

    /**
     * Closes the emitter's underlying event queue so the SSE stream terminates
     * without changing the task state (preserving INPUT_REQUIRED for resume).
     *
     * <p>
     * The just-enqueued INPUT_REQUIRED event is delivered to clients asynchronously
     * by the event-bus processor, which <em>persists before distributing</em>. A
     * bare close races that pipeline: with the in-memory store the event is
     * distributed before close takes effect, but a Redis persistence round-trip is
     * slow enough that the consumer sees a closed+empty queue and terminates before
     * the event arrives — dropping INPUT_REQUIRED from the SSE stream. We therefore
     * wait until the per-task queue reports no in-flight events (persisted
     * <em>and</em> distributed to the child consumer queue) before the graceful
     * close, which then lets the consumer drain the delivered event.
     *
     * @param emitter
     *            the agent emitter
     * @param taskId
     *            the A2A task ID for logging
     */
    private static void closeEventQueue(AgentEmitter emitter, String taskId) {
        try {
            Optional<org.a2aproject.sdk.server.events.EventQueue> queue = emitterEventQueue(emitter);
            if (queue.isPresent()) {
                closeWhenDrained(queue.get(), taskId, CLOSE_DRAIN_TIMEOUT_MS);
            }
        } catch (ReflectiveOperationException | SecurityException e) {
            log.warn("A2A closeEventQueue failed, falling back to complete() taskId={}", taskId, e);
            emitter.complete();
        }
    }

    static boolean closeWhenDrained(org.a2aproject.sdk.server.events.EventQueue queue, String taskId, long timeoutMs) {
        if (awaitInFlightDrained(queue, taskId, timeoutMs)) {
            queue.close(false, false);
            log.info("A2A eventQueue closed (INPUT_REQUIRED preserved) taskId={}", taskId);
            return true;
        }
        log.warn("A2A eventQueue still has in-flight events after {}ms; leaving it open to preserve INPUT_REQUIRED "
                + "delivery taskId={}", timeoutMs, taskId);
        return false;
    }

    private static void completeAndDrain(AgentEmitter emitter, String taskId) {
        emitter.complete();
        drainCompletedQueue(emitter, taskId);
    }

    private static void completeAndDrain(AgentEmitter emitter, String taskId, QueryResponse response) {
        if (hasResponseMetadata(response)) {
            emitter.emitEvent(completionEvent(emitter, response));
        } else {
            emitter.complete();
        }
        drainCompletedQueue(emitter, taskId);
    }

    private static void drainCompletedQueue(AgentEmitter emitter, String taskId) {
        try {
            Optional<org.a2aproject.sdk.server.events.EventQueue> queue = emitterEventQueue(emitter);
            queue.ifPresent(q -> awaitInFlightDrained(q, taskId, CLOSE_DRAIN_TIMEOUT_MS));
            log.info("A2A eventQueue drained after COMPLETED taskId={}", taskId);
        } catch (ReflectiveOperationException | SecurityException e) {
            log.debug("A2A completeAndDrain: eventQueue unavailable taskId={}", taskId, e);
        }
    }

    private void failAndDrain(AgentEmitter emitter, A2AMessageContext msgCtx, Throwable error) {
        Optional<AgentFailureDescriptor> structuredError = structuredError(error);
        String errorMessage = publicErrorMessage(error, structuredError.isPresent());
        AgentFailureDescriptor descriptor = structuredError
                .orElseGet(() -> new AgentFailureDescriptor(GENERIC_EXECUTION_ERROR, null, false));
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart(errorMessage)))
                .metadata(Map.of(A2aErrorMetadata.KEY, A2aErrorMetadata.encode(descriptor))).build();
        emitter.fail(message);
        String taskId = msgCtx.getTaskId();
        try {
            Optional<org.a2aproject.sdk.server.events.EventQueue> queue = emitterEventQueue(emitter);
            queue.ifPresent(q -> awaitInFlightDrained(q, taskId, CLOSE_DRAIN_TIMEOUT_MS));
            log.info("A2A eventQueue drained after FAILED taskId={}", taskId);
        } catch (ReflectiveOperationException | SecurityException e) {
            log.debug("A2A failAndDrain: eventQueue unavailable taskId={}", taskId, e);
        }
    }

    private static String publicErrorMessage(Throwable error, boolean isStructured) {
        boolean isPreviouslyHandled = error instanceof IllegalArgumentException
                || error instanceof IllegalStateException || error instanceof NullPointerException;
        if ((isStructured || isPreviouslyHandled) && error.getMessage() != null && !error.getMessage().isBlank()) {
            return error.getMessage();
        }
        return "Agent execution failed";
    }

    private static Optional<AgentFailureDescriptor> structuredError(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof AgentExecutionException executionException) {
                return Optional.of(executionException.getDescriptor());
            }
            current = current.getCause();
        }
        return Optional.empty();
    }

    private static Optional<AgentFailureDescriptor> failureDescriptor(Object data) {
        if (!(data instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        Object value = map.get("failure");
        if (value instanceof AgentFailureDescriptor descriptor) {
            return Optional.of(descriptor);
        }
        if (!(value instanceof Map<?, ?> descriptor)) {
            return Optional.empty();
        }
        String code = descriptor.get("code") == null ? "" : String.valueOf(descriptor.get("code"));
        if (code.isBlank()) {
            return Optional.empty();
        }
        Integer numericCode = descriptor.get("numericCode") instanceof Number number ? number.intValue() : null;
        boolean isRetryable = descriptor.get("retryable") instanceof Boolean isRetryableValue && isRetryableValue;
        return Optional.of(new AgentFailureDescriptor(code, numericCode, isRetryable));
    }

    private static Optional<org.a2aproject.sdk.server.events.EventQueue> emitterEventQueue(AgentEmitter emitter)
            throws ReflectiveOperationException {
        var f = AgentEmitter.class.getDeclaredField("eventQueue");
        f.setAccessible(true);
        Object queueObj = f.get(emitter);
        if (queueObj instanceof org.a2aproject.sdk.server.events.EventQueue q) {
            return Optional.of(q);
        }
        return Optional.empty();
    }

    /**
     * Waits until the task's parent {@code MainQueue} reports zero in-flight
     * events, i.e. the event-bus processor has persisted and distributed every
     * enqueued event (including the final INPUT_REQUIRED status) to the consumer's
     * child queue. {@code MainQueue.size()} only returns to zero after
     * {@code distributeToChildren()} and the matching semaphore release, so this is
     * the reliable "safe to close" signal. Returns early as soon as the queue
     * drains and only blocks up to the supplied timeout. A timeout or unavailable
     * queue size is reported to the caller so it can avoid closing ahead of an
     * in-flight interrupted status.
     *
     * @param childQueue
     *            the emitter's (child) event queue
     * @param taskId
     *            the A2A task ID for logging
     * @param timeoutMs
     *            maximum time to wait for in-flight events
     * @return {@code true} when the queue drained before the timeout
     */
    private static boolean awaitInFlightDrained(org.a2aproject.sdk.server.events.EventQueue childQueue, String taskId,
            long timeoutMs) {
        if (childQueue instanceof A2AInMemoryQueueManager.CloseWakeChildQueue closeWake) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (closeWake.drainSize() <= 0) {
                    return true;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(CLOSE_DRAIN_POLL_MS));
                if (Thread.currentThread().isInterrupted()) {
                    log.debug("A2A awaitInFlightDrained interrupted taskId={}", taskId);
                    return false;
                }
            }
            return closeWake.drainSize() <= 0;
        }
        Object sizeTarget = childQueue;
        try {
            var parentField = childQueue.getClass().getDeclaredField("parent");
            parentField.setAccessible(true);
            Object parent = parentField.get(childQueue);
            if (parent != null) {
                sizeTarget = parent;
            }
        } catch (ReflectiveOperationException | SecurityException e) {
            log.debug("A2A awaitInFlightDrained: no parent queue, polling child queue taskId={}", taskId);
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            var sizeMethod = sizeTarget.getClass().getMethod("size");
            sizeMethod.setAccessible(true);
            while (System.currentTimeMillis() < deadline) {
                Object size = sizeMethod.invoke(sizeTarget);
                if (size instanceof Integer i && i <= 0) {
                    return true;
                }
                Thread.sleep(CLOSE_DRAIN_POLL_MS);
            }
            return false;
        } catch (InterruptedException e) {
            log.debug("A2A awaitInFlightDrained interrupted taskId={}", taskId);
        } catch (ReflectiveOperationException | SecurityException e) {
            log.debug("A2A awaitInFlightDrained: size() unavailable taskId={}", taskId);
        }
        return false;
    }

    @Override
    public void close() {
        deferredInputs.close();
    }

    @Override
    public void cancel(RequestContext ctx, AgentEmitter emitter) {
        String contextId = ctx.getContextId();
        AtomicBoolean cancelled = activeCancellations.get(contextId);
        if (cancelled != null) {
            cancelled.set(true);
        }
        orchestrator.cancelActive(contextId);
        deferredInputs.cancelTask(ctx.getTaskId());
        closeAsyncBatchState(ctx.getTaskId());
        emitter.cancel();
    }
}
