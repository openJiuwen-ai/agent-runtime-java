/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallback;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackHandler;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.input.RootInputInvocation;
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
import java.util.concurrent.CancellationException;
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
 * @since 0.1.0
 */
public class A2AEnabledServeOrchestrator implements ServeOrchestrator, A2aPushNotificationCallbackHandler {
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
     *            global remote invocation concurrency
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
        this.batchCoordinator = new RemoteInvocationBatchCoordinator(taskStore, remoteAgentCaller, agentId,
            maxConcurrency, maxQueueSize, queueTimeoutSeconds,
            continuation == null ? request -> { } : continuation::submit, projectionHook, taskResultHook);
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
        this.batchCoordinator = new RemoteInvocationBatchCoordinator(taskStore, remoteAgentCaller, agentId,
                dispatcher, continuation::submit, projectionHook, taskResultHook);
    }

    /**
     * Stops this instance's pending dispatches without releasing other targets' resources.
     */
    public void stopDispatching() {
        batchCoordinator.stopDispatching();
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        log.info("Orchestrator query START conversationId={}", request.getConversationId());
        Optional<Object> taskToken = Optional.empty();
        RootInputInvocation input = RootInputInvocation.none();
        try {
            taskToken = agentHandler.prepareTask(request);
            input = RootInputInvocation.begin(request);
            ServeRequest current = request;
            while (true) {
                QueryResumeResult resumeResult = syncResumePending(current, NOOP_OBSERVER);
                if (resumeResult.response() != null) {
                    return input.returned(resumeResult.response());
                }
                if (resumeResult.request().isEmpty()) {
                    return input.returned(buildInterruptQueryResponse(request.getConversationId()));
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
                    return input.returned(response);
                }

                Optional<ServeRequest> interruptResult = handleQueryInterrupt(interruptData, current, response,
                    NOOP_OBSERVER);
                if (interruptResult.isEmpty()) {
                    return input.returned(response);
                }
                current = interruptResult.get();
            }
        } catch (RuntimeException | Error failure) {
            input.failed();
            throw failure;
        } finally {
            // Empty token means prepareTask acquired nothing (e.g. busy
            // rejection) — completeTask must not disturb the other task.
            try {
                input.completeTask(agentHandler, taskToken);
            } finally {
                input.finish(false);
            }
        }
    }

    @Override
    public boolean onAccepted(A2aPushNotificationCallback callback) {
        return callback != null && batchCoordinator.recoverCallback(callback.task());
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        log.info("Orchestrator streamQuery START conversationId={}", request.getConversationId());
        var handle = streamRegistry.register(request.getConversationId());
        TerminalQueryStreamObserver terminalObserver = new TerminalQueryStreamObserver(observer);
        ServeRequest current = request;
        Optional<Object> taskToken = Optional.empty();
        RootInputInvocation input = RootInputInvocation.none();
        try {
            taskToken = agentHandler.prepareTask(request);
            input = RootInputInvocation.begin(request);
            QueryStreamObserver observed = input.observe(observer);
            if (observed != observer) {
                terminalObserver = new TerminalQueryStreamObserver(observed);
            }
            while (!handle.isCancelled() && !terminalObserver.isCancelled()) {
                Optional<ServeRequest> opt = tryResumePending(current, terminalObserver);
                if (opt.isEmpty()) {
                    return;
                }
                current = opt.get();

                Optional<QueryChunk> interrupt = runAgentAndCaptureInterrupt(current, terminalObserver, handle, input);
                if (interrupt.isEmpty()) {
                    return;
                }

                Optional<ServeRequest> interruptResult = handleInterrupt(interrupt.get(), current, terminalObserver);
                if (interruptResult.isEmpty()) {
                    return;
                }
                current = interruptResult.get();
            }
        } catch (RuntimeException | Error failure) {
            if (failure instanceof CancellationException) {
                input.cancelled();
            } else {
                input.failed();
            }
            throw failure;
        } finally {
            // Empty token means prepareTask acquired nothing (e.g. busy
            // rejection) — completeTask must not disturb the other task.
            try {
                completeTaskAndRelease(taskToken, terminalObserver, input);
            } finally {
                try {
                    batchCoordinator.abortResume(current);
                } finally {
                    streamRegistry.unregister(request.getConversationId(), handle);
                    input.finish(handle.isCancelled());
                }
            }
        }
    }

    private void completeTaskAndRelease(Optional<Object> taskToken, TerminalQueryStreamObserver observer,
            RootInputInvocation input) {
        try {
            input.completeTask(agentHandler, taskToken);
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
     * @param input
     *            the admitted input invocation
     * @return the interrupt chunk, or empty if the stream completed normally
     */
    private Optional<QueryChunk> runAgentAndCaptureInterrupt(ServeRequest current, QueryStreamObserver observer,
            StreamCancellationHandle handle, RootInputInvocation input) {
        AgentStreamState state = new AgentStreamState(input);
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
            boolean isExecutionCancelled = handle.isCancelled();
            if (isExecutionCancelled) {
                // Record cancellation before the deferred empty completion is delivered.
                state.input.cancelled();
            }
            if (response != null && !isExecutionCancelled && !observer.isCancelled()) {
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
        private final RootInputInvocation input;
        private final java.util.concurrent.atomic.AtomicReference<QueryChunk> interruptHolder =
                new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean coreCompleted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean callbackFailed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean completionNotified =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private AgentStreamState(RootInputInvocation input) {
            this.input = input;
        }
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
            taskStore.delete(taskId);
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
            return Optional.empty();
        }
        String answer = joinRemoteAnswers(resolution);
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, answer));
        Map<String, Object> metadata = directResponseMetadata(resolution);
        if (metadata.isEmpty()) {
            observer.onComplete();
        } else {
            observer.onComplete(new QueryResponse(Map.of("role", "assistant", "content", answer),
                    current.getConversationId(), metadata));
        }
        return Optional.empty();
    }

    private Optional<ServeRequest> claimBatchResume(ServeRequest current,
            RemoteInvocationBatchCoordinator.BatchResolution resolution, QueryStreamObserver observer) {
        ServeRequest resume = buildBatchResumeRequest(current, resolution);
        if (!batchCoordinator.claimCoreResume(resume, resolution.batchId())) {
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
                return QueryResumeResult.respond(new QueryResponse(result, current.getConversationId(),
                        directResponseMetadata(resolution)));
            }
            ServeRequest resume = buildBatchResumeRequest(current, resolution);
            if (!batchCoordinator.claimCoreResume(resume, resolution.batchId())) {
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
        resume.setInputTurnContext(original.getInputTurnContext());
        resume.setModelName(resolution.parentModelName());
        // Direct remote replies use the latest ingress metadata; local continuation restores its own metadata.
        Map<String, Object> metadata = RemoteInvocationBatchMapper.cleanRequestMetadata(
                resolution.parentParamsMetadata());
        copyRuntimeMetadata(original, metadata, "runtime.parentTaskId");
        copyRuntimeMetadata(original, metadata, "_interrupt");
        metadata.put("runtime.remoteToolResults", new LinkedHashMap<>(resolution.results()));
        metadata.put("runtime.remoteBatchId", resolution.batchId());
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

        private TerminalQueryStreamObserver(QueryStreamObserver delegate) {
            this.delegate = delegate;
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
                delegate.onError(failure);
                return;
            }
            callback.action().run();
        }

        private record TerminalCallback(Runnable action, boolean isError) {
        }
    }
}
