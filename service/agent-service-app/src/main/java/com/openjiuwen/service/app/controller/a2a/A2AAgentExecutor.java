/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.openjiuwen.service.app.input.RootInputInvocation;
import com.openjiuwen.service.app.input.RootInputInvocation.DeferredSettlement;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeInputBoundaryFactory;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.service.spec.spi.ServeRootState;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.QueueClosedEvent;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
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
import java.util.concurrent.atomic.AtomicBoolean;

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

    private final ServeOrchestrator orchestrator;

    private final A2AProtocolAdapter adapter;

    private final TaskAdmissionGate admissionGate;

    private final TaskAdmissionListener admissionListener;

    private final AdmissionReleaseCoordinator admissionCoordinator;

    private java.util.function.Consumer<ServeRequest> deferredDispatch = request -> {
    };

    private final A2ADeferredInputQueue deferredInputs = new A2ADeferredInputQueue(4096, 64);

    private org.a2aproject.sdk.server.tasks.TaskStore deferredTaskStore;

    private final ChunkMapper chunkMapper = new ChunkMapper();

    private final ConcurrentMap<String, InputRound> activeRounds = new ConcurrentHashMap<>();

    private ServeInputBoundaryFactory inputBoundaryFactory;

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
    }

    /**
     * Configures the optional in-process extension before publishing this executor.
     *
     * @param factory the host's input boundary factory
     */
    public void setInputBoundaryFactory(ServeInputBoundaryFactory factory) {
        this.inputBoundaryFactory = factory;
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
        var lease = deferredInputs.claim(inputScope(target), context.getTaskId());
        if (lease.isEmpty()) {
            return;
        }
        ServeRequest request = lease.get().input();
        var metadata = new LinkedHashMap<>(request.getMetadata());
        if (context.getTask() != null) {
            findStoredInterrupt(context.getTask()).ifPresent(value -> metadata.put(INTERRUPT, value));
        }
        request.setMetadata(metadata);
        InputRound round = new InputRound(lease.get(), false, true);
        try {
            executeOwnedRequest(context, A2AMessageContext.from(context), request, emitter, round);
        } finally {
            if (round.hasStarted) {
                releaseInputRound(round, request);
            } else {
                deferredInputs.retry(round.lease);
            }
        }
    }

    @Override
    public void execute(RequestContext ctx, AgentEmitter emitter) {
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
        executeRequest(ctx, msgCtx, req, emitter, true);
    }

    void continueTask(RequestContext ctx, ServeRequest request, AgentEmitter emitter) {
        executeRequest(ctx, A2AMessageContext.from(ctx), request, emitter, false);
    }

    private void executeRequest(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter,
            boolean isUserInput) {
        boolean isResuming = ctx.getTask() != null && ctx.getTask().status() != null
                && ctx.getTask().status().state() == TaskState.TASK_STATE_INPUT_REQUIRED;
        var lease = isResuming
                ? deferredInputs.resume(inputScope(req), msgCtx.getTaskId())
                : deferredInputs.begin(inputScope(req), msgCtx.getTaskId());
        if (lease.isEmpty()) {
            throw new A2AError(A2AErrorCodes.INTERNAL.code(), "Conversation already executing",
                    Map.of("businessCode", "CONVERSATION_BUSY"));
        }
        var round = new InputRound(lease.get(), isUserInput && ctx.getTask() == null, isUserInput);
        try {
            executeOwnedRequest(ctx, msgCtx, req, emitter, round);
        } finally {
            releaseInputRound(round, req);
        }
    }

    private void executeOwnedRequest(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req,
            AgentEmitter emitter, InputRound round) {
        boolean hasPreAcquiredPermit = consumePreAcquiredAdmission(ctx);
        if (!hasPreAcquiredPermit && admissionGate != null) {
            Optional<String> eventRejection = admissionCoordinator.checkEventSafety();
            if (eventRejection.isPresent()) {
                logRejected(req.getConversationId(), eventRejection.get());
                throw admissionError(eventRejection.get());
            }
            if (!admissionGate.tryAcquire()) {
                String businessCode = admissionCoordinator.classifyPoolExhaustion();
                logRejected(req.getConversationId(), businessCode);
                throw admissionError(businessCode);
            }
        }
        Optional<AdmissionReleaseCoordinator.ReleaseLease> roundLease = admissionCoordinator != null
                ? admissionCoordinator.register(msgCtx.getTaskId(), req.getConversationId(), admissionListener)
                : Optional.empty();
        try {
            if (admissionGate != null) {
                log.info("[CONCURRENCY] task_admitted taskId={} conversationId={} currentActive={} maxConcurrent={}",
                        msgCtx.getTaskId(), req.getConversationId(), admissionGate.currentCount(),
                        admissionGate.limit());
            }
            // Inside the try so a throwing listener still reaches the
            // finally-side round completion; the release itself belongs to
            // the coordinator (consequence-landed), not to this block.
            if (admissionGate != null && admissionListener != null) {
                admissionListener.onAdmitted(msgCtx.getTaskId(), req.getConversationId());
            }
            executeAdmitted(ctx, msgCtx, req, emitter, round);
        } finally {
            if (admissionCoordinator != null) {
                roundLease.ifPresent(admissionCoordinator::completeRound);
            }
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

        activeRounds.put(msgCtx.getTaskId(), round);
        try {
            waitForRound(ctx, msgCtx, req, emitter, round);
        } finally {
            activeRounds.remove(msgCtx.getTaskId(), round);
        }
    }

    private void waitForRound(RequestContext ctx, A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter,
            InputRound round) {
        FutureTask<Void> execution = new FutureTask<>(() -> {
            runAdmittedRound(msgCtx, req, emitter, round);
            return null;
        });
        execution.run();
        try {
            execution.get();
        } catch (InterruptedException failure) {
            throw new IllegalStateException("A2A execution interrupted", failure);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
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
            log.error("Agent execution failed for contextId={}", ctx.getContextId(), runtimeFailure);
            failAndDrain(emitter, msgCtx, runtimeFailure, round);
        }
    }

    private void runAdmittedRound(A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter, InputRound round) {
        if (!round.begin(req, round.isUserInput ? inputBoundaryFactory : null, () -> {
            if (round.isNewTask) {
                emitter.submit(msgCtx.getA2aMessage());
            }
            recordDeferredInput(round.lease, emitter, msgCtx);
            emitter.startWork();
        })) {
            return;
        }
        if (req.isStream()) {
            executeStreaming(msgCtx, req, emitter, round);
        } else {
            executeQuery(msgCtx, req, emitter, round);
        }
    }

    private void executeStreaming(A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter, InputRound round) {
        StreamingState state = new StreamingState(msgCtx, emitter, inputScope(req), round);
        ServeRequest current = req;
        while (!round.isCancelled) {
            RoundObserver observer = new RoundObserver(streamingObserver(state));
            orchestrator.streamQuery(current, observer);
            Optional<ServeRequest> next = advanceWaitingInput(round, current, observer.interrupt);
            if (next.isEmpty()) {
                observer.flush();
                return;
            }
            ServeRequest followup = next.get();
            if (!round.begin(followup, inputBoundaryFactory, () -> {
                state.history.finish(emitter, null);
                recordDeferredRound(followup, round.lease, emitter, msgCtx);
            })) {
                return;
            }
            current = followup;
        }
    }

    private QueryStreamObserver streamingObserver(StreamingState state) {
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (!state.completed.get() && !state.round.isCancelled) {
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
                return state.round.isCancelled;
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
        if (!state.round.isCancelled) {
            log.info("A2A stream complete taskId={}", state.msgCtx.getTaskId());
            state.history.finish(state.emitter, response);
            completeAndDrain(state.emitter, state.msgCtx.getTaskId(), response, state.round);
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
            failAndDrain(state.emitter, state.msgCtx, error, state.round);
        }
    }

    private void handleStreamingChunk(QueryChunk chunk, StreamingState state) {
        if (state.decided()) {
            return;
        }
        if (QueryChunk.TYPE_CANCEL.equals(chunk.getType())) {
            log.info("A2A cancel requested by the execution side taskId={} contextId={} reason={}",
                    state.msgCtx.getTaskId(), state.msgCtx.getContextId(), cancelReason(chunk.getData()));
            cancelTask(state.msgCtx, state.emitter, state.round);
            return;
        }
        if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            state.failed.set(true);
            failAndDrain(state.emitter, state.msgCtx, streamChunkFailure(chunk), state.round);
            return;
        }
        if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
            log.info("A2A interrupt detected taskId={} contextId={} message={}", state.msgCtx.getTaskId(),
                    state.msgCtx.getContextId(), chunk.getData() instanceof Map<?, ?> map ? map.get("message") : null);
            state.history.finish(state.emitter, null);
            acceptWaiting(state, chunk);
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

    private void acceptWaiting(StreamingState state, QueryChunk chunk) {
        boolean isAccepted = state.round.emit(ServeRootState.WAITING_INPUT, () -> {
            if (chunk.getData() instanceof Map<?, ?> interruptData) {
                state.emitter.requiresInput(statusMessage(interruptData, state.scope, state.msgCtx.getTaskId()));
            } else {
                state.emitter.requiresInput();
            }
        });
        if (isAccepted) {
            closeEventQueue(state.emitter, state.msgCtx.getTaskId());
        }
    }

    private static final class StreamingState {
        private final A2AMessageContext msgCtx;
        private final AgentEmitter emitter;
        private final A2ADeferredInputQueue.Scope scope;
        private final InputRound round;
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
            return round.isCancelled || interrupted.get() || failed.get() || completed.get();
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

    private void executeQuery(A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter, InputRound round) {
        ServeRequest current = req;
        while (!round.isCancelled) {
            QueryResponse response = orchestrator.query(current);
            if (round.isCancelled) {
                return;
            }
            Map<?, ?> interrupt = response.getResult() instanceof Map<?, ?> result
                    && !result.containsKey(CANCEL) && result.get(INTERRUPT) instanceof Map<?, ?> value ? value : null;
            if (interrupt != null) {
                recordInterruptedReply(emitter, response, interrupt);
            }
            Optional<ServeRequest> next = advanceWaitingInput(round, current, interrupt);
            if (next.isEmpty()) {
                finishQuery(msgCtx, current, emitter, response, round);
                return;
            }
            ServeRequest followup = next.get();
            if (!round.begin(followup, inputBoundaryFactory,
                    () -> recordDeferredRound(followup, round.lease, emitter, msgCtx))) {
                return;
            }
            current = followup;
        }
    }

    private void finishQuery(A2AMessageContext msgCtx, ServeRequest req, AgentEmitter emitter, QueryResponse response,
            InputRound round) {
        if (response.getResult() instanceof Map<?, ?> cancelResult && cancelResult.containsKey(CANCEL)) {
            log.info("A2A cancel requested by the execution side taskId={} contextId={} reason={}", msgCtx.getTaskId(),
                    msgCtx.getContextId(), cancelReason(cancelResult.get(CANCEL)));
            cancelTask(msgCtx, emitter, round);
            return;
        }
        if (response.getResult() instanceof Map<?, ?> result
                && result.get(INTERRUPT) instanceof Map<?, ?> interruptData) {
            log.info("A2A query interrupt detected taskId={} contextId={}", msgCtx.getTaskId(), msgCtx.getContextId());
            if (round.emit(ServeRootState.WAITING_INPUT,
                    () -> emitter.requiresInput(statusMessage(interruptData, inputScope(req), msgCtx.getTaskId())))) {
                closeEventQueue(emitter, msgCtx.getTaskId());
            }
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
        completeAndDrain(emitter, msgCtx.getTaskId(), response, round);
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
            AgentEmitter emitter, A2AMessageContext context) {
        if (request.getMetadata().get(INTERRUPT) instanceof Map<?, ?> interrupt) {
            emitter.updateStatus(TaskState.TASK_STATE_WORKING,
                    statusMessage(interrupt, inputScope(request), context.getTaskId()));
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

    private Optional<ServeRequest> advanceWaitingInput(InputRound round, ServeRequest current, Map<?, ?> interrupt) {
        if (interrupt == null) {
            return Optional.empty();
        }
        Optional<A2ADeferredInputQueue.Lease> next;
        DeferredSettlement waiting;
        synchronized (round) {
            if (round.isCancelled) {
                return Optional.empty();
            }
            next = deferredInputs.advance(round.lease);
            if (next.isEmpty()) {
                return Optional.empty();
            }
            round.lease = next.get();
            // The queue accepted the pause and assigned the next user input to this owner.
            round.accepted = ServeRootState.WAITING_INPUT;
            waiting = round.settlement;
        }
        waiting.accept(ServeRootState.WAITING_INPUT);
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
        boolean hasPendingInput = deferredInputs.release(round.lease,
                round.accepted != ServeRootState.WAITING_INPUT || round.isCancelled);
        if (hasPendingInput) {
            deferredDispatch.accept(request);
        }
    }

    private static final class InputRound {
        private final boolean isNewTask;
        private final boolean isUserInput;
        private A2ADeferredInputQueue.Lease lease;
        private boolean hasStarted;
        private volatile boolean isCancelled;
        private volatile ServeRootState accepted;
        private DeferredSettlement settlement;

        private InputRound(A2ADeferredInputQueue.Lease lease, boolean isNewTask, boolean isUserInput) {
            this.lease = lease;
            this.isNewTask = isNewTask;
            this.isUserInput = isUserInput;
        }

        private synchronized boolean begin(ServeRequest request, ServeInputBoundaryFactory factory, Runnable start) {
            if (isCancelled) {
                return false;
            }
            settlement = RootInputInvocation.defer(request, factory);
            accepted = null;
            start.run();
            return true;
        }

        private boolean emit(ServeRootState state, Runnable emission) {
            DeferredSettlement target;
            synchronized (this) {
                if (accepted != null || isCancelled) {
                    return false;
                }
                emission.run();
                accepted = state;
                isCancelled = state == ServeRootState.CANCELLED;
                target = settlement;
            }
            if (target != null) {
                target.accept(state);
            }
            return true;
        }

        private void cancel(AgentEmitter emitter) {
            DeferredSettlement target = null;
            synchronized (this) {
                if (isCancelled) {
                    return;
                }
                if (accepted != null && accepted != ServeRootState.WAITING_INPUT) {
                    throw new TaskNotCancelableError();
                }
                emitter.cancel();
                isCancelled = true;
                if (accepted == null) {
                    accepted = ServeRootState.CANCELLED;
                    target = settlement;
                }
            }
            if (target != null) {
                target.accept(ServeRootState.CANCELLED);
            }
        }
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
     * @param round the active request round
     */
    private void cancelTask(A2AMessageContext msgCtx, AgentEmitter emitter, InputRound round) {
        if (round.emit(ServeRootState.CANCELLED, emitter::cancel)) {
            orchestrator.cancelActive(msgCtx.getContextId());
            closeEventQueue(emitter, msgCtx.getTaskId());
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

    private Message statusMessage(Map<?, ?> interruptData, A2ADeferredInputQueue.Scope scope, String taskId) {
        String message = interruptData.get("message") instanceof String text && !text.isBlank()
                ? text
                : "Input required";
        return Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart(message)))
                .metadata(Map.of(INTERRUPT, interruptData, INPUT_SCOPE, scopeData(scope), INPUT_IDS,
                        List.copyOf(deferredInputs.accepted(scope, taskId))))
                .build();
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
        } catch (ReflectiveOperationException | SecurityException failure) {
            log.warn("A2A event queue unavailable after accepting a task outcome taskId={}", taskId, failure);
        }
    }

    static void closeWhenDrained(org.a2aproject.sdk.server.events.EventQueue queue, String taskId, long timeoutMs) {
        if (awaitInFlightDrained(queue, taskId, timeoutMs)) {
            try {
                queue.close(false, false);
            } catch (RuntimeException | AssertionError failure) {
                if (!queue.isClosed()) {
                    retryQueueClose(queue, taskId);
                }
                log.warn("A2A graceful queue close initially failed taskId={}", taskId, failure);
            }
            return;
        }
        log.warn("A2A eventQueue still has in-flight events after {}ms; leaving it open to preserve INPUT_REQUIRED "
                + "delivery taskId={}", timeoutMs, taskId);
    }

    private static void retryQueueClose(org.a2aproject.sdk.server.events.EventQueue queue, String taskId) {
        try {
            // The accepted event has already drained. Retry only the SDK transport close.
            queue.close(false, false);
        } catch (RuntimeException | AssertionError failure) {
            log.warn("A2A graceful queue close retry failed taskId={}", taskId, failure);
            signalConsumerClose(queue, taskId);
        }
    }

    private static void signalConsumerClose(org.a2aproject.sdk.server.events.EventQueue queue, String taskId) {
        try {
            if (!queue.isClosed()) {
                // The SDK consumes this marker locally without publishing a new task status.
                queue.enqueueEventLocalOnly(new QueueClosedEvent(taskId));
            }
        } catch (RuntimeException | AssertionError failure) {
            log.warn("A2A local queue close signal failed taskId={}", taskId, failure);
        }
    }

    private static void completeAndDrain(AgentEmitter emitter, String taskId, QueryResponse response,
            InputRound round) {
        if (round.emit(ServeRootState.COMPLETED, () -> {
            if (hasResponseMetadata(response)) {
                emitter.emitEvent(completionEvent(emitter, response));
            } else {
                emitter.complete();
            }
        })) {
            drainCompletedQueue(emitter, taskId);
        }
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

    private void failAndDrain(AgentEmitter emitter, A2AMessageContext msgCtx, Throwable error, InputRound round) {
        Optional<AgentFailureDescriptor> structuredError = structuredError(error);
        String errorMessage = publicErrorMessage(error, structuredError.isPresent());
        AgentFailureDescriptor descriptor = structuredError
                .orElseGet(() -> new AgentFailureDescriptor(GENERIC_EXECUTION_ERROR, null, false));
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart(errorMessage)))
                .metadata(Map.of(A2aErrorMetadata.KEY, A2aErrorMetadata.encode(descriptor))).build();
        if (!round.emit(ServeRootState.FAILED, () -> emitter.fail(message))) {
            return;
        }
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
        InputRound round = activeRounds.get(ctx.getTaskId());
        if (round == null) {
            emitter.cancel();
        } else {
            round.cancel(emitter);
        }
        orchestrator.cancelActive(contextId);
        deferredInputs.cancelTask(ctx.getTaskId());
    }
}
