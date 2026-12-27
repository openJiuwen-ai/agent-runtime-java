/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.concurrency.TaskAdmissionHandoff;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallback;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackHandler;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncAccepted;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncFailure;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncInputRequired;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncTerminalTask;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.lifecycle.StreamCancellationHandle;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.tasks.TaskPersistenceException;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A2A-aware orchestrator with interrupt-resume chain.
 *
 * <p>Delegates {@code a2a_delegate} interrupts (single-agent or parallel batch)
 * to {@link RemoteInvocationBatchCoordinator}, which fans out
 * {@link com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller#callOutcome}
 * invocations and aggregates their outcomes into a single resume or
 * input-required signal. Non-a2a interrupts are forwarded to the client as
 * {@code INPUT_REQUIRED}.
 *
 * <p>A2A-specific task lifecycle: {@code query}/{@code streamQuery} wrap the
 * delegation in an interrupt-resume loop — a request may be re-driven several
 * times (remote-tool roundtrips) before it completes. The
 * {@link AgentHandler#prepareTask}/{@link AgentHandler#completeTask} hooks are
 * called around the whole loop, so a task-scoped agent acquired in
 * {@code prepareTask} is reused across all loop iterations and released only
 * after the final iteration ends.
 *
 * <p>{@code maxConcurrency} bounds only the number of remote call attempts that
 * execute concurrently in this Runtime process (the local dispatcher running
 * limit). After an async delegation receives a pending outcome, the local
 * attempt slot is released while the remote task may keep running; the total
 * number of remote tasks still pending after a pending outcome is not bounded by
 * {@code maxConcurrency}, matching the HTTP callback delegation mode.
 *
 * <p>Recovery reliability (process restart, coordinator rebuild, cross-instance
 * correlation lookup, compound-failure retries of an in-flight advance) is out of
 * scope for iteration 1; this instance owns the in-memory correlation index and
 * resume claims and relies on the persisted batch shadow in the shared task
 * store.
 *
 * @since 0.1.0
 */
public class A2AEnabledServeOrchestrator implements ServeOrchestrator, A2aPushNotificationCallbackHandler,
        RemoteAsyncDelegationSink, RemoteAsyncDelegationSink.AsyncRuntimeHooks {
    private static final Logger log = LoggerFactory.getLogger(A2AEnabledServeOrchestrator.class);

    /**
     * No-op stream observer used as a sentinel in sync/query mode.
     */
    private static final QueryStreamObserver NOOP_OBSERVER = new QueryStreamObserver() {
        @Override
        public void onNext(QueryChunk chunk) {
        }

        @Override
        public void onComplete() {
        }

        @Override
        public void onError(Throwable e) {
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    private static final String A2A_DELEGATE_KIND = "a2a_delegate";

    private static final String CLIENT_TOOL_KIND = "client_tool";

    private static final String MIXED_INTERRUPT_ERROR = "CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED";

    private static final String CORE_RESUME_IN_FLIGHT = "REMOTE_BATCH_CORE_RESUME_IN_FLIGHT";

    private final AgentHandler agentHandler;

    private final TaskStore taskStore;

    private final ActiveStreamRegistry streamRegistry;

    private final RemoteInvocationBatchCoordinator batchCoordinator;

    private final A2ATaskContinuation continuation;

    private final AsyncDelegationIntake asyncDelegationIntake;

    private volatile boolean isAsyncDelegationEnabled;

    /**
     * Constructs the orchestrator with explicit remote invocation limits.
     *
     * @param agentHandler
     *            the local agent handler
     * @param taskStore
     *            the A2A task store for shadow tasks
     * @param remoteAgentCaller
     *            the remote agent caller SPI; consumed by the batch coordinator
     * @param streamRegistry
     *            the active stream registry for cancellation
     * @param agentId
     *            this agent's identity for shadow task key namespacing
     * @param maxConcurrency
     *            maximum remote call attempts running concurrently in this Runtime process; does not
     *            limit remote tasks still pending after an async outcome
     * @param maxQueueSize
     *            global pending invocation capacity
     * @param queueTimeoutSeconds
     *            maximum queue wait
     */
    public A2AEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
        RemoteAgentCaller remoteAgentCaller, ActiveStreamRegistry streamRegistry, String agentId,
        int maxConcurrency, int maxQueueSize, long queueTimeoutSeconds) {
        this(agentHandler, taskStore, remoteAgentCaller, streamRegistry, agentId, maxConcurrency, maxQueueSize,
                queueTimeoutSeconds, null);
    }

    public A2AEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
        RemoteAgentCaller remoteAgentCaller, ActiveStreamRegistry streamRegistry, String agentId,
        int maxConcurrency, int maxQueueSize, long queueTimeoutSeconds, A2ATaskContinuation continuation) {
        this(agentHandler, taskStore, remoteAgentCaller, streamRegistry, agentId, maxConcurrency, maxQueueSize,
                queueTimeoutSeconds, continuation, null, null);
    }

    public A2AEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
        RemoteAgentCaller remoteAgentCaller, ActiveStreamRegistry streamRegistry, String agentId,
        int maxConcurrency, int maxQueueSize, long queueTimeoutSeconds, A2ATaskContinuation continuation,
        RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook) {
        this.agentHandler = agentHandler;
        this.taskStore = taskStore;
        this.streamRegistry = streamRegistry;
        this.continuation = continuation;
        this.batchCoordinator = new RemoteInvocationBatchCoordinator(taskStore, remoteAgentCaller, agentId,
            maxConcurrency, maxQueueSize, queueTimeoutSeconds,
            continuation == null ? request -> { } : continuation::submit, projectionHook, taskResultHook,
            continuation == null ? null : continuation::publishParentInputRequired);
        this.asyncDelegationIntake = new DefaultAsyncDelegationIntake(batchCoordinator);
        if (continuation != null) {
            continuation.setAsyncHooks(this);
        }
    }

    /**
     * Creates a target-local orchestrator with a process-owned dispatch budget.
     *
     * @param agentHandler original registered handler
     * @param taskStore target's final task store
     * @param remoteAgentCaller target-bound wrapper over the shared remote client
     * @param streamRegistry target-local cancellation registry
     * @param agentId stable registration identifier
     * @param dispatcher process-wide running and queue budget
     * @param continuation target-local continuation
     */
    public A2AEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
            RemoteAgentCaller remoteAgentCaller, ActiveStreamRegistry streamRegistry, String agentId,
            RemoteInvocationDispatcher dispatcher, A2ATaskContinuation continuation) {
        this(agentHandler, taskStore, remoteAgentCaller, streamRegistry, agentId, dispatcher, continuation, null, null);
    }

    public A2AEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
            RemoteAgentCaller remoteAgentCaller, ActiveStreamRegistry streamRegistry, String agentId,
            RemoteInvocationDispatcher dispatcher, A2ATaskContinuation continuation,
            RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook) {
        this.agentHandler = agentHandler;
        this.taskStore = taskStore;
        this.streamRegistry = streamRegistry;
        this.continuation = continuation;
        this.batchCoordinator = new RemoteInvocationBatchCoordinator(taskStore, remoteAgentCaller, agentId,
                dispatcher, continuation == null ? request -> { } : continuation::submit, projectionHook,
                taskResultHook, continuation == null ? null : continuation::publishParentInputRequired);
        this.asyncDelegationIntake = new DefaultAsyncDelegationIntake(batchCoordinator);
        if (continuation != null) {
            continuation.setAsyncHooks(this);
        }
    }

    /**
     * Stops this instance's pending dispatches without releasing other targets' resources.
     */
    public void stopDispatching() {
        batchCoordinator.stopDispatching();
    }

    /**
     * Closes async batch state owned by a Task being cancelled, including correlation
     * index entries, scheduled deadlines, and pending input-required notifications.
     *
     * @param taskId parent or shadow Task id being cancelled
     */
    public void closeAsyncBatchForTask(String taskId) {
        batchCoordinator.closeAsyncBatchForTask(taskId);
    }

    /**
     * Releases coordinator-owned scheduler resources when this orchestrator is closed.
     */
    public void close() {
        batchCoordinator.close();
    }

    /**
     * Returns the adapter-visible async delegation intake facade backed by this orchestrator's
     * single coordinator.
     *
     * @return intake facade
     */
    public AsyncDelegationIntake asyncDelegationIntake() {
        return asyncDelegationIntake;
    }

    /**
     * Wires app-internal admission support into the coordinator and continuation. Called by
     * Runtime auto-configuration after construction; the coordinator and callback remain
     * non-bean objects.
     *
     * @param handoff adapter-visible admission handoff
     * @param runtime app-internal admission runtime
     */
    public void configureAdmission(TaskAdmissionHandoff handoff, TaskAdmissionRuntime runtime) {
        batchCoordinator.admissionHandoff(handoff);
        if (continuation != null) {
            batchCoordinator.ticketContinuation(continuation::submitWithTicket);
            continuation.configureRecovery(runtime, new DefaultRecoveryDeferredCallback(batchCoordinator));
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        log.info("Orchestrator query START conversationId={}", request.getConversationId());
        Optional<Object> taskToken = Optional.empty();
        ServeRequest current = request;
        try {
            taskToken = agentHandler.prepareTask(request);
            while (true) {
                QueryResumeResult resumeResult = syncResumePending(current, NOOP_OBSERVER);
                if (resumeResult.response() != null) {
                    return resumeResult.response();
                }
                if (resumeResult.request().isEmpty()) {
                    return buildInterruptQueryResponse(request.getConversationId());
                }
                current = resumeResult.request().get();

                QueryResponse response;
                try {
                    response = agentHandler.query(current);
                } catch (RuntimeException | Error ex) {
                    batchCoordinator.abortResume(current);
                    throw ex;
                }
                batchCoordinator.completeResume(current);
                Map<String, Object> interruptData = extractInterruptFromResponse(response);
                if (interruptData.isEmpty()) {
                    return response;
                }

                Optional<ServeRequest> interruptResult = handleQueryInterrupt(interruptData, current, response,
                    NOOP_OBSERVER);
                if (interruptResult.isEmpty()) {
                    return response;
                }
                current = interruptResult.get();
            }
        } finally {
            try {
                // Empty token means prepareTask acquired nothing (e.g. busy
                // rejection) — completeTask must not disturb the other task.
                agentHandler.completeTask(taskToken);
            } finally {
                releaseUnfinishedDirectDelivery(current);
            }
        }
    }

    @Override
    public boolean onAccepted(A2aPushNotificationCallback callback) {
        return callback != null && batchCoordinator.recoverCallback(callback.task());
    }

    @Override
    public AsyncDelegationReceipt onAccepted(AsyncAccepted accepted) {
        return batchCoordinator.onAccepted(accepted);
    }

    @Override
    public AsyncDelegationReceipt onInputRequired(AsyncInputRequired input) {
        return batchCoordinator.onInputRequired(input);
    }

    @Override
    public AsyncDelegationReceipt onTerminalTask(AsyncTerminalTask terminal) {
        return batchCoordinator.onTerminalTask(terminal);
    }

    @Override
    public AsyncDelegationReceipt onRejectedOrFailed(AsyncFailure failure) {
        return batchCoordinator.onRejectedOrFailed(failure);
    }

    @Override
    public void registerClosedListener(AsyncClosedListener listener) {
        batchCoordinator.registerClosedListener(listener);
    }

    RemoteInvocationBatchCoordinator batchCoordinator() {
        return batchCoordinator;
    }

    /**
     * Configures the per-member async T1/T2 timeouts; {@code -1} disables the corresponding timer.
     *
     * @param executionNoticeTimeoutMs T1 timeout in milliseconds, or {@code -1}
     * @param resultTimeoutMs T2 timeout in milliseconds, or {@code -1}
     */
    public void configureAsyncTimeouts(long executionNoticeTimeoutMs, long resultTimeoutMs) {
        batchCoordinator.configureAsyncTimeouts(executionNoticeTimeoutMs, resultTimeoutMs);
    }

    /**
     * Enables or disables asynchronous remote delegation for this orchestrator.
     *
     * @param isEnabled whether async delegation is enabled
     */
    public void enableAsyncDelegation(boolean isEnabled) {
        this.isAsyncDelegationEnabled = isEnabled;
        batchCoordinator.enableAsyncDelegation(isEnabled);
        if (continuation != null) {
            continuation.configureAsyncDelegation(isEnabled, null);
        }
    }

    /**
     * Reports whether asynchronous remote delegation is enabled.
     *
     * @return whether async delegation is enabled
     */
    public boolean isAsyncDelegationEnabled() {
        return isAsyncDelegationEnabled;
    }

    @Override
    public AsyncParentGate parentGate() {
        return batchCoordinator.parentGate();
    }

    @Override
    public Optional<AsyncRoundSnapshot> roundSnapshot(String parentTaskId) {
        return batchCoordinator.roundSnapshot(parentTaskId);
    }

    @Override
    public Optional<String> beginExecutionRound(String parentTaskId, String batchId) {
        return batchCoordinator.beginExecutionRound(parentTaskId, batchId);
    }

    @Override
    public boolean markWaitingPersisted(String parentTaskId, String batchId, String roundToken) {
        return batchCoordinator.markWaitingPersisted(parentTaskId, batchId, roundToken);
    }

    @Override
    public boolean markRoundExited(String parentTaskId, String batchId, String roundToken) {
        return batchCoordinator.markRoundExited(parentTaskId, batchId, roundToken);
    }

    @Override
    public boolean releasePreClaimedResume(String parentTaskId, String batchId, String roundToken) {
        return batchCoordinator.releasePreClaimedResume(parentTaskId, batchId, roundToken);
    }

    @Override
    public boolean isPreClaimedResume(ServeRequest request, String batchId) {
        return batchCoordinator.isPreClaimedResume(request, batchId);
    }

    @Override
    public void tryAdvance(String parentTaskId, String batchId, String roundToken) {
        batchCoordinator.tryAdvance(parentTaskId, batchId, roundToken);
    }

    @Override
    public boolean failResume(String parentTaskId, String batchId, String roundToken, String reasonCode) {
        return batchCoordinator.failResume(parentTaskId, batchId, roundToken, reasonCode);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        log.info("Orchestrator streamQuery START conversationId={}", request.getConversationId());
        var handle = streamRegistry.register(request.getConversationId());
        TerminalQueryStreamObserver terminalObserver = new TerminalQueryStreamObserver(observer);
        ServeRequest current = request;
        Optional<Object> taskToken = Optional.empty();
        try {
            taskToken = agentHandler.prepareTask(request);
            while (!handle.isCancelled() && !terminalObserver.isCancelled()) {
                Optional<ServeRequest> opt = tryResumePending(current, terminalObserver);
                if (opt.isEmpty()) {
                    return;
                }
                current = opt.get();

                Optional<QueryChunk> interrupt = runAgentAndCaptureInterrupt(current, terminalObserver, handle);
                if (interrupt.isEmpty()) {
                    return;
                }

                Optional<ServeRequest> interruptResult = handleInterrupt(interrupt.get(), current, terminalObserver);
                if (interruptResult.isEmpty()) {
                    return;
                }
                current = interruptResult.get();
            }
        } finally {
            // Empty token means prepareTask acquired nothing (e.g. busy
            // rejection) — completeTask must not disturb the other task.
            try {
                completeTaskAndRelease(taskToken, terminalObserver);
            } finally {
                try {
                    batchCoordinator.abortResume(current);
                } finally {
                    try {
                        releaseUnfinishedDirectDelivery(current);
                    } finally {
                        streamRegistry.unregister(request.getConversationId(), handle);
                    }
                }
            }
        }
    }

    private void releaseUnfinishedDirectDelivery(ServeRequest current) {
        if (current == null || current.getMetadata() == null) {
            return;
        }
        Object marker = current.getMetadata().get(RemoteInvocationBatchCoordinator.PRE_CLAIMED_METADATA_KEY);
        String batchId = marker == null ? "" : String.valueOf(marker);
        if (batchId.isBlank()) {
            Object remoteBatchId = current.getMetadata().get("runtime.remoteBatchId");
            batchId = remoteBatchId == null ? "" : String.valueOf(remoteBatchId);
        }
        if (batchId.isBlank() || !batchCoordinator.isPreClaimedResume(current, batchId)) {
            return;
        }
        try {
            batchCoordinator.releaseDirectDeliveryForRetry(current, batchId);
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Direct delivery retry release failed batchId={}", batchId, ex);
        }
    }

    private void completeTaskAndRelease(Optional<Object> taskToken, TerminalQueryStreamObserver observer) {
        try {
            agentHandler.completeTask(taskToken);
        } catch (RuntimeException | Error failure) {
            try {
                observer.releaseTerminalOnFailure(failure);
            } catch (RuntimeException | Error callbackFailure) {
                if (callbackFailure != failure) {
                    failure.addSuppressed(callbackFailure);
                }
            }
            throw failure;
        }
        observer.releaseTerminal();
    }

    /**
     * If a pending remote task exists, resume it.
     *
     * @param current
     *            the current serve request
     * @param observer
     *            the query stream observer
     * @return the next {@link ServeRequest} to continue with, or
     *         {@link Optional#empty()} if the loop should stop
     */
    private Optional<ServeRequest> tryResumePending(ServeRequest current, QueryStreamObserver observer) {
        if (isClientToolResume(current)) {
            return Optional.of(current);
        }
        Optional<java.util.concurrent.CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution>> batchResume =
            batchCoordinator.resume(current, observer);
        if (batchResume.isPresent()) {
            try {
                return streamBatchResolution(current, batchResume.get().get(), observer);
            } catch (InterruptedException ex) {
                observer.onError(ex);
                return Optional.empty();
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                observer.onError(cause);
                return Optional.empty();
            }
        }
        return Optional.of(current);
    }

    /**
     * Runs the agent and captures any interrupt chunk.
     *
     * @param current
     *            the current serve request
     * @param observer
     *            the query stream observer
     * @param handle
     *            the stream cancellation handle
     * @return the interrupt chunk, or empty if the stream completed normally
     */
    private Optional<QueryChunk> runAgentAndCaptureInterrupt(ServeRequest current, QueryStreamObserver observer,
        StreamCancellationHandle handle) {
        AgentStreamState state = new AgentStreamState();
        try {
            agentHandler.streamQuery(current, agentStreamObserver(current, observer, handle, state));
        } catch (RuntimeException | Error ex) {
            if (!state.coreCompleted.get()) {
                batchCoordinator.abortResume(current);
            }
            throw ex;
        }
        return state.callbackFailed.get() ? Optional.empty() : Optional.ofNullable(state.interruptHolder.get());
    }

    private QueryStreamObserver agentStreamObserver(ServeRequest current, QueryStreamObserver observer,
            StreamCancellationHandle handle, AgentStreamState state) {
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
                    state.interruptHolder.set(chunk);
                    return;
                }
                observer.onNext(chunk);
            }

            @Override
            public void onComplete() {
                finishAgentStream(current, observer, handle, state, null);
            }

            @Override
            public void onComplete(QueryResponse response) {
                finishAgentStream(current, observer, handle, state, response);
            }

            @Override
            public void onError(Throwable error) {
                failAgentStream(current, observer, state, error);
            }

            @Override
            public boolean isCancelled() {
                return handle.isCancelled() || observer.isCancelled();
            }
        };
    }

    private void finishAgentStream(ServeRequest current, QueryStreamObserver observer,
            StreamCancellationHandle handle, AgentStreamState state, QueryResponse response) {
        if (!state.completionNotified.compareAndSet(false, true)) {
            return;
        }
        if (handle.isCancelled() || observer.isCancelled()) {
            batchCoordinator.abortResume(current);
        } else {
            state.coreCompleted.set(true);
            batchCoordinator.completeResume(current);
        }
        if (state.interruptHolder.get() == null) {
            if (response != null && !handle.isCancelled() && !observer.isCancelled()) {
                observer.onComplete(response);
            } else {
                observer.onComplete();
            }
        }
    }

    private void failAgentStream(ServeRequest current, QueryStreamObserver observer,
            AgentStreamState state, Throwable error) {
        if (!state.completionNotified.compareAndSet(false, true)) {
            return;
        }
        state.callbackFailed.set(true);
        if (!state.coreCompleted.get()) {
            batchCoordinator.abortResume(current);
        }
        log.error("Agent stream error", error);
        observer.onError(error);
    }

    private static final class AgentStreamState {
        private final java.util.concurrent.atomic.AtomicReference<QueryChunk> interruptHolder =
                new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean coreCompleted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean callbackFailed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean completionNotified =
                new java.util.concurrent.atomic.AtomicBoolean(false);
    }

    /**
     * Routes an interrupt chunk.
     *
     * @param interrupt
     *            the interrupt chunk
     * @param current
     *            the current serve request
     * @param observer
     *            the query stream observer
     * @return the next {@link ServeRequest} to continue with, or
     *         {@link Optional#empty()} if the loop should stop
     */
    private Optional<ServeRequest> handleInterrupt(QueryChunk interrupt, ServeRequest current,
        QueryStreamObserver observer) {
        Map<String, Object> rawInterrupt = interruptMap(interrupt);
        if (isCoordinatorInterrupt(rawInterrupt)) {
            try {
                RemoteInvocationBatchCoordinator.BatchResolution resolution =
                    batchCoordinator.execute(rawInterrupt, current, observer).get();
                return streamBatchResolution(current, resolution, observer);
            } catch (InterruptedException ex) {
                observer.onError(ex);
                return Optional.empty();
            } catch (ExecutionException ex) {
                observer.onError(ex.getCause() != null ? ex.getCause() : ex);
                return Optional.empty();
            }
        }
        if (hasRemoteDelegateItem(rawInterrupt)) {
            observer.onError(new IllegalArgumentException(
                MIXED_INTERRUPT_ERROR + ": mixed A2A and non-A2A interrupts"));
            return Optional.empty();
        }
        if (isRemoteDelegate(rawInterrupt)) {
            observer.onError(new IllegalArgumentException("CORE_INTERRUPT_CORRELATION_MISSING"));
            return Optional.empty();
        }
        Object interruptKind = rawInterrupt.get("context") instanceof Map<?, ?> context
            ? context.get("_interrupt_kind") : "batch";
        log.info("Orchestrator forwarding local interrupt to client interruptKind={} convId={}",
            interruptKind, current.getConversationId());
        observer.onNext(interrupt);
        observer.onComplete();
        return Optional.empty();
    }

    @Override
    public void cancelActive(String conversationId) {
        streamRegistry.cancel(conversationId);
    }

    @Override
    public void resetConversation(String conversationId) {
        cancelActive(conversationId);
        agentHandler.clearSession(conversationId);
        Set<String> taskIds = collectResetTaskIds(conversationId);
        for (String taskId : taskIds) {
            batchCoordinator.closeAsyncBatchForTask(taskId);
            taskStore.delete(taskId);
            batchCoordinator.clearPendingInputNotification(taskId);
        }
        log.info("Reset {}: {} A2A tasks cleaned", conversationId, taskIds.size());
    }

    /**
     * The capability probe follows the delegate handler: this orchestrator
     * forwards the issue #117 session operations to the handler, so it
     * supports them exactly when the handler does.
     *
     * @return {@code true} when the delegate handler implements the session
     *         operations
     */
    @Override
    public boolean supportsSessionOperations() {
        return agentHandler.supportsSessionOperations();
    }

    /**
     * Resumes a user-paused session by delegating to the handler's explicit
     * resume entry (issue #117): the handler flips the persisted PAUSED step
     * cursor back to RUNNING and continues the execution from that boundary.
     * The delegation drives the prepareTask/completeTask hooks like every
     * other request-scoped delegation.
     *
     * @param sessionId session id of the paused session
     */
    @Override
    public void resumeSession(String sessionId) {
        requireSessionOperations("resume");
        log.info("Resuming paused session for session_id={}", sessionId);
        ServeRequest request = sessionOperationRequest(sessionId);
        Optional<Object> taskToken = Optional.empty();
        try {
            taskToken = agentHandler.prepareTask(request);
            agentHandler.resumeSession(sessionId);
        } finally {
            agentHandler.completeTask(taskToken);
        }
    }

    /**
     * Publishes the user pause intent through the handler (issue #117): the
     * executing agent loop stops at its next step boundary with the PAUSED
     * cursor persisted. The delegation drives the prepareTask/completeTask
     * hooks so the intent is published under the same request-scoped
     * resources a regular query delegation would hold.
     *
     * @param sessionId session id of the running session
     * @param pauseInfo pause metadata persisted with the paused cursor
     */
    @Override
    public void requestPause(String sessionId, Map<String, Object> pauseInfo) {
        requireSessionOperations("pause");
        log.info("Requesting pause for session_id={}", sessionId);
        ServeRequest request = sessionOperationRequest(sessionId);
        Optional<Object> taskToken = Optional.empty();
        try {
            taskToken = agentHandler.prepareTask(request);
            agentHandler.requestPause(sessionId, pauseInfo);
        } finally {
            agentHandler.completeTask(taskToken);
        }
    }

    /**
     * Compacts the persisted context of an idle session by delegating to the
     * handler (issue #117): the handler restores the session from the
     * checkpoint, runs the compression processors, and persists the compacted
     * state. The delegation drives the prepareTask/completeTask hooks like
     * every other request-scoped delegation.
     *
     * @param sessionId session id of the idle session
     * @param options compression options (processor types, thresholds); may
     *                be null for the default strategy
     * @return a result map with the compression outcome
     */
    @Override
    public Map<String, Object> compactSession(String sessionId, Map<String, Object> options) {
        requireSessionOperations("compact");
        log.info("Compacting session for session_id={}", sessionId);
        ServeRequest request = sessionOperationRequest(sessionId);
        Optional<Object> taskToken = Optional.empty();
        try {
            taskToken = agentHandler.prepareTask(request);
            return agentHandler.compactSession(sessionId, options);
        } finally {
            agentHandler.completeTask(taskToken);
        }
    }

    /**
     * Builds the minimal serve request identifying a session-operations
     * delegation: the prepareTask hook keys its request-scoped resources on
     * the conversation id, mirroring what a regular query delegation for the
     * same session would carry.
     *
     * @param sessionId target session id
     * @return the serve request for the delegation
     */
    private static ServeRequest sessionOperationRequest(String sessionId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(sessionId);
        return request;
    }

    /**
     * Guards the session-operations delegations against handlers without
     * pause/resume/compact support: delegating anyway would make a pause a
     * silent no-op followed by an interrupt that leaves the session without
     * a persisted pause point - unresumable.
     *
     * @param operation operation name for the error message
     */
    private void requireSessionOperations(String operation) {
        if (!agentHandler.supportsSessionOperations()) {
            throw new IllegalStateException("Session operation '" + operation
                    + "' is not supported by the configured agent handler");
        }
    }

    private Set<String> collectResetTaskIds(String conversationId) {
        Set<String> taskIds = new LinkedHashSet<>();
        Set<String> seenTokens = new LinkedHashSet<>();
        String pageToken = null;
        // Read every page before deleting: custom stores may use position-based cursors.
        do {
            var page = taskStore.list(ListTasksParams.builder().contextId(conversationId)
                    .pageToken(pageToken)
                    .historyLength(0).includeArtifacts(false).build());
            if (page == null || page.tasks() == null) {
                throw new TaskPersistenceException("TaskStore returned an invalid page during conversation reset");
            }
            for (Task task : page.tasks()) {
                if (task == null || task.id() == null || task.id().isBlank()) {
                    throw new TaskPersistenceException("TaskStore returned an invalid task during conversation reset");
                }
                taskIds.add(task.id());
            }
            pageToken = page.nextPageToken();
            if (pageToken == null || pageToken.isBlank()) {
                return taskIds;
            }
            if (!seenTokens.add(pageToken)) {
                throw new TaskPersistenceException("TaskStore repeated a page token during conversation reset");
            }
        } while (true);
    }

    private record QueryResumeResult(Optional<ServeRequest> request, QueryResponse response) {
        static QueryResumeResult continueWith(ServeRequest request) {
            return new QueryResumeResult(Optional.of(request), null);
        }

        static QueryResumeResult stop() {
            return new QueryResumeResult(Optional.empty(), null);
        }

        static QueryResumeResult respond(QueryResponse response) {
            return new QueryResumeResult(Optional.empty(), response);
        }
    }

    /**
     * Sync variant of {@link #tryResumePending} for non-streaming query mode.
     *
     * @param current
     *            the current serve request
     * @param outputObserver
     *            observer for remote business output
     * @return the next {@link ServeRequest} to continue with, or
     *         {@link Optional#empty()} if the loop should stop
     */
    private QueryResumeResult syncResumePending(ServeRequest current, QueryStreamObserver outputObserver) {
        if (isClientToolResume(current)) {
            return QueryResumeResult.continueWith(current);
        }
        Optional<java.util.concurrent.CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution>> batchResume =
            batchCoordinator.resume(current, outputObserver);
        if (batchResume.isPresent()) {
            try {
                return queryBatchResolution(current, batchResume.get().get(), null);
            } catch (InterruptedException ex) {
                return QueryResumeResult.stop();
            } catch (ExecutionException ex) {
                throw new IllegalStateException("Remote batch resume failed", ex.getCause());
            }
        }
        return QueryResumeResult.continueWith(current);
    }

    /**
     * Handles a2a_delegate interrupt in query mode: forwards once to the remote
     * agent. When {@code resolution.shouldResume()} is {@code true} (tool-call path),
     * the remote's answer is fed back to the parent handler as a tool result.
     * When {@code false} (intent-workflow path), the remote's answer is this
     * layer's final answer and is returned directly without re-invoking the
     * agent.
     *
     * @param interruptData
     *            the interrupt data map
     * @param current
     *            the current serve request
     * @param response
     *            the query response
     * @param outputObserver
     *            observer for remote business output
     * @return the next {@link ServeRequest} to continue with, or
     *         {@link Optional#empty()} if the loop should stop
     */
    private Optional<ServeRequest> handleQueryInterrupt(Map<String, Object> interruptData, ServeRequest current,
        QueryResponse response, QueryStreamObserver outputObserver) {
        if (isCoordinatorInterrupt(interruptData)) {
            try {
                QueryResumeResult batchResult = queryBatchResolution(current,
                    batchCoordinator.execute(interruptData, current, outputObserver).get(), response);
                if (batchResult.response() != null) {
                    response.setResult(batchResult.response().getResult());
                    response.setMetadata(batchResult.response().getMetadata());
                    return Optional.empty();
                }
                return batchResult.request();
            } catch (InterruptedException ex) {
                return Optional.empty();
            } catch (ExecutionException ex) {
                throw new IllegalStateException("Remote batch execution failed", ex.getCause());
            }
        }
        if (hasRemoteDelegateItem(interruptData)) {
            throw new IllegalArgumentException(MIXED_INTERRUPT_ERROR + ": mixed A2A and non-A2A interrupts");
        }
        if (isRemoteDelegate(interruptData)) {
            throw new IllegalArgumentException("CORE_INTERRUPT_CORRELATION_MISSING");
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractInterruptFromResponse(QueryResponse response) {
        if (response.getResult() instanceof Map<?, ?> m && m.get("_interrupt") instanceof Map<?, ?> interrupt) {
            return (Map<String, Object>) interrupt;
        }
        return new LinkedHashMap<>();
    }

    private Optional<ServeRequest> streamBatchResolution(ServeRequest current,
            RemoteInvocationBatchCoordinator.BatchResolution resolution, QueryStreamObserver observer) {
        if (!resolution.isReadyToResume()) {
            return streamInputRequiredBatch(resolution, observer);
        }
        if (!resolution.shouldResume()) {
            return streamDirectBatchResponse(current, resolution, observer);
        }
        return claimBatchResume(current, resolution, observer);
    }

    private Optional<ServeRequest> streamInputRequiredBatch(
            RemoteInvocationBatchCoordinator.BatchResolution resolution, QueryStreamObserver observer) {
        observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, resolution.interrupt()));
        observer.onComplete();
        return Optional.empty();
    }

    private Optional<ServeRequest> streamDirectBatchResponse(ServeRequest current,
            RemoteInvocationBatchCoordinator.BatchResolution resolution, QueryStreamObserver observer) {
        if (observer.isCancelled()) {
            releaseDirectDeliveryForRetryQuietly(current, resolution.batchId());
            return Optional.empty();
        }
        String answer = joinRemoteAnswers(resolution);
        Map<String, Object> metadata = directResponseMetadata(resolution);
        Runnable onDelivered = () -> batchCoordinator.completeDirectDelivery(current, resolution.batchId());
        Runnable onFailed = () -> releaseDirectDeliveryForRetryQuietly(current, resolution.batchId());
        TerminalQueryStreamObserver terminalObserver = observer instanceof TerminalQueryStreamObserver terminal
                ? terminal : null;
        try {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, answer));
            if (terminalObserver != null) {
                // Terminal callbacks are deferred until task-scoped resources are released; the direct
                // delivery cleanup runs only after the downstream terminal callback actually succeeds.
                terminalObserver.setDirectDeliveryHooks(onDelivered, onFailed);
            }
            if (metadata.isEmpty()) {
                observer.onComplete();
            } else {
                observer.onComplete(new QueryResponse(Map.of("role", "assistant", "content", answer),
                        current.getConversationId(), metadata));
            }
            if (terminalObserver == null) {
                onDelivered.run();
            }
            return Optional.empty();
        } catch (RuntimeException | Error ex) {
            if (terminalObserver != null) {
                terminalObserver.clearDirectDeliveryHooks();
            }
            onFailed.run();
            throw ex;
        }
    }

    private void releaseDirectDeliveryForRetryQuietly(ServeRequest current, String batchId) {
        try {
            batchCoordinator.releaseDirectDeliveryForRetry(current, batchId);
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Direct delivery retry release failed batchId={}", batchId, ex);
        }
    }

    private Optional<ServeRequest> claimBatchResume(ServeRequest current,
            RemoteInvocationBatchCoordinator.BatchResolution resolution, QueryStreamObserver observer) {
        ServeRequest resume = buildBatchResumeRequest(current, resolution);
        boolean isPreClaimed = batchCoordinator.isPreClaimedResume(current, resolution.batchId());
        if (!isPreClaimed && !batchCoordinator.claimCoreResume(resume, resolution.batchId())) {
            observer.onError(new IllegalStateException(CORE_RESUME_IN_FLIGHT + ": " + resolution.batchId()));
            return Optional.empty();
        }
        return Optional.of(resume);
    }

    private QueryResumeResult queryBatchResolution(ServeRequest current,
            RemoteInvocationBatchCoordinator.BatchResolution resolution, QueryResponse response) {
        if (resolution.isReadyToResume()) {
            if (!resolution.shouldResume()) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("role", "assistant");
                result.put("content", joinRemoteAnswers(resolution));
                QueryResponse direct = new QueryResponse(result, current.getConversationId(),
                        directResponseMetadata(resolution));
                batchCoordinator.completeDirectDelivery(current, resolution.batchId());
                return QueryResumeResult.respond(direct);
            }
            ServeRequest resume = buildBatchResumeRequest(current, resolution);
            boolean isPreClaimed = batchCoordinator.isPreClaimedResume(current, resolution.batchId());
            if (!isPreClaimed && !batchCoordinator.claimCoreResume(resume, resolution.batchId())) {
                throw new IllegalStateException(CORE_RESUME_IN_FLIGHT + ": " + resolution.batchId());
            }
            return QueryResumeResult.continueWith(resume);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        if (response != null && response.getResult() instanceof Map<?, ?> existing) {
            existing.forEach((key, value) -> result.put(String.valueOf(key), value));
        } else {
            result.put("role", "assistant");
        }
        result.put("content", resolution.interrupt().getOrDefault("message", "Remote agent requires input"));
        result.put("_interrupt", resolution.interrupt());
        return QueryResumeResult.respond(new QueryResponse(result, current.getConversationId()));
    }

    private static String joinRemoteAnswers(RemoteInvocationBatchCoordinator.BatchResolution resolution) {
        if (resolution.results().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        resolution.results().values().forEach(value -> {
            if (value == null) {
                return;
            }
            String text = value instanceof Map<?, ?> map && map.get("ok") instanceof Boolean isOk && !isOk
                ? "" : String.valueOf(value);
            if (!text.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        });
        return sb.toString();
    }

    private static Map<String, Object> directResponseMetadata(
            RemoteInvocationBatchCoordinator.BatchResolution resolution) {
        if (resolution.results().size() == 1) {
            String toolCallId = resolution.results().keySet().iterator().next();
            if (resolution.responseMetadata().get(toolCallId) instanceof Map<?, ?> metadata) {
                Map<String, Object> result = new LinkedHashMap<>();
                metadata.forEach((key, value) -> result.put(String.valueOf(key), value));
                return result;
            }
            return Map.of();
        }
        return resolution.responseMetadata();
    }

    private static ServeRequest buildBatchResumeRequest(ServeRequest original,
            RemoteInvocationBatchCoordinator.BatchResolution resolution) {
        ServeRequest resume = new ServeRequest();
        resume.setConversationId(original.getConversationId());
        resume.setStream(original.isStream());
        resume.setMessages(original.getMessages());
        resume.setUserId(original.getUserId());
        resume.setSpaceId(original.getSpaceId());
        resume.setTenantId(original.getTenantId());
        resume.setModelName(resolution.parentModelName());
        // Direct remote replies use the latest ingress metadata; local continuation restores its own metadata.
        Map<String, Object> metadata = RemoteInvocationBatchMapper.cleanRequestMetadata(
                resolution.parentParamsMetadata());
        Object parentTaskId = original.getMetadata().containsKey("runtime.parentTaskId")
                ? original.getMetadata().get("runtime.parentTaskId") : null;
        Object interrupt = original.getMetadata().containsKey("_interrupt")
                ? original.getMetadata().get("_interrupt") : null;
        RemoteInvocationBatchMapper.putResumeMetadata(metadata, parentTaskId, resolution.batchId(), interrupt);
        copyRuntimeMetadata(original, metadata, "runtime.a2a.executionRoundId");
        metadata.put("runtime.remoteToolResults", new LinkedHashMap<>(resolution.results()));
        resume.setMetadata(metadata);
        resume.setRemoteResponseMetadata(new LinkedHashMap<>(resolution.responseMetadata()));
        return resume;
    }

    private static void copyRuntimeMetadata(ServeRequest source, Map<String, Object> target, String key) {
        if (source.getMetadata().containsKey(key)) {
            target.put(key, source.getMetadata().get(key));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> interruptMap(QueryChunk chunk) {
        if (chunk != null && chunk.getData() instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, value) -> result.put(String.valueOf(key), value));
            return result;
        }
        return Map.of();
    }

    private static boolean isCoordinatorInterrupt(Map<String, Object> interrupt) {
        if (interrupt.get("items") instanceof List<?> items) {
            if (items.isEmpty()) {
                return false;
            }
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> itemMap)
                        || !(itemMap.get("context") instanceof Map<?, ?> context)
                        || !A2A_DELEGATE_KIND.equals(context.get("_interrupt_kind"))) {
                    return false;
                }
            }
            return true;
        }
        return "__interaction__".equals(interrupt.get("type"))
            && isRemoteDelegate(interrupt)
            && interrupt.get("toolCallId") instanceof String toolCallId
            && !toolCallId.isBlank();
    }

    private static boolean isClientToolResume(ServeRequest request) {
        if (request == null || request.getMetadata() == null
                || !(request.getMetadata().get("_interrupt") instanceof Map<?, ?> interrupt)) {
            return false;
        }
        return isAllInterruptKind(interrupt, CLIENT_TOOL_KIND);
    }

    private static boolean isAllInterruptKind(Map<?, ?> interrupt, String kind) {
        if (interrupt.get("items") instanceof List<?> items) {
            return !items.isEmpty() && items.stream().allMatch(item -> hasInterruptKind(item, kind));
        }
        return hasInterruptKind(interrupt, kind);
    }

    private static boolean hasInterruptKind(Object item, String kind) {
        return item instanceof Map<?, ?> map
                && map.get("context") instanceof Map<?, ?> context
                && kind.equals(context.get("_interrupt_kind"));
    }

    private static boolean isRemoteDelegate(Map<String, Object> interrupt) {
        return interrupt.get("context") instanceof Map<?, ?> context
            && A2A_DELEGATE_KIND.equals(context.get("_interrupt_kind"));
    }

    private static boolean hasRemoteDelegateItem(Map<String, Object> interrupt) {
        if (!(interrupt.get("items") instanceof List<?> items)) {
            return false;
        }
        return items.stream().anyMatch(item -> item instanceof Map<?, ?> itemMap
            && itemMap.get("context") instanceof Map<?, ?> context
            && A2A_DELEGATE_KIND.equals(context.get("_interrupt_kind")));
    }

    private static QueryResponse buildInterruptQueryResponse(String convId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("_interrupt", Map.of("message", "Remote agent requires input"));
        return new QueryResponse(result, convId);
    }

    /**
     * Holds terminal callbacks until request-scoped resources have been released or release has failed.
     */
    private static final class TerminalQueryStreamObserver implements QueryStreamObserver {
        private final QueryStreamObserver delegate;

        private final AtomicReference<TerminalCallback> terminal = new AtomicReference<>();

        private final AtomicReference<Throwable> releaseFailure = new AtomicReference<>();

        private final AtomicBoolean released = new AtomicBoolean();

        private Runnable directDeliveryOnSuccess;

        private Runnable directDeliveryOnFailure;

        private TerminalQueryStreamObserver(QueryStreamObserver delegate) {
            this.delegate = delegate;
        }

        private void setDirectDeliveryHooks(Runnable onSuccess, Runnable onFailure) {
            this.directDeliveryOnSuccess = onSuccess;
            this.directDeliveryOnFailure = onFailure;
        }

        private void clearDirectDeliveryHooks() {
            this.directDeliveryOnSuccess = null;
            this.directDeliveryOnFailure = null;
        }

        @Override
        public void onNext(QueryChunk chunk) {
            delegate.onNext(chunk);
        }

        @Override
        public void onComplete() {
            deferTerminal(new TerminalCallback(delegate::onComplete, false));
        }

        @Override
        public void onComplete(QueryResponse response) {
            deferTerminal(new TerminalCallback(() -> delegate.onComplete(response), false));
        }

        @Override
        public void onError(Throwable error) {
            deferTerminal(new TerminalCallback(() -> delegate.onError(error), true));
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }

        private void deferTerminal(TerminalCallback callback) {
            terminal.set(callback);
            if (released.get()) {
                dispatchTerminal();
            }
        }

        private void releaseTerminal() {
            released.set(true);
            dispatchTerminal();
        }

        private void releaseTerminalOnFailure(Throwable failure) {
            releaseFailure.set(failure);
            released.set(true);
            dispatchTerminal();
        }

        private void dispatchTerminal() {
            TerminalCallback callback = terminal.getAndSet(null);
            if (callback == null) {
                return;
            }
            Throwable failure = releaseFailure.get();
            if (failure != null && !callback.isError()) {
                Runnable failureHook = takeDirectDeliveryFailureHook();
                directDeliveryOnSuccess = null;
                runDirectDeliveryHook(failureHook);
                delegate.onError(failure);
                return;
            }
            Runnable successHook = takeDirectDeliverySuccessHook();
            Runnable failureHook = takeDirectDeliveryFailureHook();
            try {
                callback.action().run();
            } catch (RuntimeException | Error ex) {
                runDirectDeliveryHook(failureHook);
                throw ex;
            }
            runDirectDeliveryHook(successHook);
        }

        private Runnable takeDirectDeliverySuccessHook() {
            Runnable hook = directDeliveryOnSuccess;
            directDeliveryOnSuccess = null;
            return hook;
        }

        private Runnable takeDirectDeliveryFailureHook() {
            Runnable hook = directDeliveryOnFailure;
            directDeliveryOnFailure = null;
            return hook;
        }

        private static void runDirectDeliveryHook(Runnable hook) {
            if (hook == null) {
                return;
            }
            try {
                hook.run();
            } catch (RuntimeException | Error ex) {
                log.warn("Direct delivery cleanup hook failed", ex);
            }
        }

        private record TerminalCallback(Runnable action, boolean isError) {
        }
    }
}
