/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.openjiuwen.service.app.concurrency.ExecutionTicket;
import com.openjiuwen.service.app.concurrency.PollTicket;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.app.orchestrator.RecoveryDeferredCallback;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Re-enters the existing A2A task event pipeline for a callback continuation.
 *
 * <p>When the continuation is rejected by the task admission gate (transient
 * overload), it is retried with exponential backoff on a dedicated single-thread
 * scheduler instead of being dropped. The retry budget bounds the total window
 * (1s + 2s + 4s + 8s + 16s); once exhausted the continuation is abandoned and the
 * parent task stays in INPUT_REQUIRED until the client resumes it manually.
 *
 * @since 0.1.0
 */
public class A2ATaskContinuation {
    /**
     * Base delay for the exponential backoff; package-private for tests.
     */
    static final long DEFAULT_RETRY_BASE_DELAY_MS = 1000L;

    private static final Logger log = LoggerFactory.getLogger(A2ATaskContinuation.class);

    private static final String PARENT_TASK_ID = "runtime.parentTaskId";

    private static final String REMOTE_BATCH_ID = "runtime.remoteBatchId";

    private static final Duration INPUT_REQUIRED_WAIT = Duration.ofSeconds(10);

    private static final long INPUT_REQUIRED_PUBLISH_TIMEOUT_MS = INPUT_REQUIRED_WAIT.toMillis();

    private static final long INPUT_REQUIRED_POLL_MS = 20L;

    private static final int MAX_ADMISSION_RETRIES = 5;

    private static final String PRE_CLAIMED = "runtime.a2a.preClaimed";

    private static final String ROUND_TOKEN = "runtime.a2a.executionRoundId";

    private static final String REMOTE_TOOL_INPUTS = "runtime.remoteToolInputs";

    private static final String CORRELATION_METADATA = "runtime.a2a.correlationId";

    /** Backoff jitter ratio (±20%) — prevents lockstep retries across instances. */
    private static final double RETRY_JITTER_RATIO = 0.2;

    private final TaskStore taskStore;

    private final QueueManager queueManager;

    private final ObjectProvider<A2AAgentExecutor> agentExecutorProvider;

    private final Executor executor;

    private final long retryBaseDelayMs;

    /**
     * Dispatches retry attempts after a delay on a single daemon thread.
     * Re-submits work to the shared executor; CallerRunsPolicy may run the
     * continuation on this thread when that executor is saturated.
     */
    private final ScheduledExecutorService retryScheduler;

    private final boolean isRetrySchedulerOwned;

    private final Object lifecycleLock = new Object();

    private final Set<ScheduledFuture<?>> pendingRetries = new HashSet<>();

    private final Set<String> activeInputs = ConcurrentHashMap.newKeySet();

    private final Set<String> inputWakeups = ConcurrentHashMap.newKeySet();

    private volatile boolean isStopped;

    /**
     * Continuation markers with the number of admission retries used so far.
     */
    private final ConcurrentHashMap<String, AtomicInteger> activeContinuations = new ConcurrentHashMap<>();

    private volatile AsyncRuntimeHooks asyncHooks;

    private volatile boolean isAsyncDelegationEnabled;

    private volatile Executor asyncExecutor;

    private volatile TaskAdmissionRuntime admissionRuntime;

    private volatile RecoveryDeferredCallback recoveryDeferredCallback;

    /**
     * Creates the continuation adapter with the default retry backoff.
     *
     * @param taskStore the A2A task store
     * @param queueManager the SDK queue manager
     * @param agentExecutorProvider lazy agent executor provider to avoid a bean cycle
     * @param executor the shared execution pool for continuation attempts
     */
    public A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor) {
        this(taskStore, queueManager, agentExecutorProvider, executor, DEFAULT_RETRY_BASE_DELAY_MS);
    }

    /**
     * Creates a target-local continuation that borrows a process retry scheduler.
     *
     * @param taskStore final target store
     * @param queueManager target queues
     * @param agentExecutorProvider fixed local provider, bound before startup
     * @param executor shared execution pool
     * @param retryScheduler process-owned retry scheduler
     */
    public A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor,
            ScheduledExecutorService retryScheduler) {
        this(taskStore, queueManager, agentExecutorProvider, executor, DEFAULT_RETRY_BASE_DELAY_MS, retryScheduler,
                false);
    }

    /**
     * Creates the continuation adapter with a configurable retry backoff base delay.
     *
     * @param taskStore the A2A task store
     * @param queueManager the SDK queue manager
     * @param agentExecutorProvider lazy agent executor provider to avoid a bean cycle
     * @param executor the shared execution pool for continuation attempts
     * @param retryBaseDelayMs base delay in milliseconds for the exponential backoff
     */
    A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor, long retryBaseDelayMs) {
        this(taskStore, queueManager, agentExecutorProvider, executor, retryBaseDelayMs,
                new ScheduledThreadPoolExecutor(1, new RetryThreadFactory()), true);
    }

    private A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor, long retryBaseDelayMs,
            ScheduledExecutorService retryScheduler, boolean isRetrySchedulerOwned) {
        this.taskStore = taskStore;
        this.queueManager = queueManager;
        this.agentExecutorProvider = agentExecutorProvider;
        this.executor = executor;
        this.retryBaseDelayMs = retryBaseDelayMs;
        this.retryScheduler = retryScheduler;
        this.isRetrySchedulerOwned = isRetrySchedulerOwned;
    }

    /**
     * Binds the orchestrator-provided async runtime hooks. Hooks stay null in sync
     * mode, keeping the legacy continuation path untouched.
     *
     * @param hooks async runtime hooks
     */
    public void setAsyncHooks(AsyncRuntimeHooks hooks) {
        this.asyncHooks = hooks;
    }

    /**
     * Configures the async continuation dispatch executor.
     *
     * @param isEnabled whether async delegation is enabled
     * @param asyncExecutor executor for async continuation work
     */
    public void configureAsyncDelegation(boolean isEnabled, Executor asyncExecutor) {
        this.isAsyncDelegationEnabled = isEnabled;
        if (asyncExecutor != null) {
            this.asyncExecutor = asyncExecutor;
        }
    }

    /**
     * Wires app-internal recovery admission and deferred-attempt callback.
     *
     * @param runtime app-internal admission runtime
     * @param callback deferred-attempt callback (may be null for legacy paths)
     */
    public void configureRecovery(TaskAdmissionRuntime runtime, RecoveryDeferredCallback callback) {
        this.admissionRuntime = runtime;
        this.recoveryDeferredCallback = callback;
    }

    /**
     * Schedules a single parent task continuation without adding an inbound message.
     *
     * @param request trusted request restored from the remote batch shadow
     */
    public void submit(ServeRequest request) {
        submitWithTicket(request, null);
    }

    /**
     * Schedules a parent continuation carrying an optional response/recovery poll ticket.
     * The ticket is bound to the recovery execution context before the executor starts and
     * is closed/abandoned if scheduling or preparation fails before adoption.
     *
     * @param request continuation request restored from the shadow
     * @param pollTicket response poll ticket, or null for no-permit paths
     */
    public void submitWithTicket(ServeRequest request, PollTicket pollTicket) {
        if (isStopped) {
            closeTicket(pollTicket);
            return;
        }
        boolean isAsync = isAsyncContinuationRequest(request);
        String taskId;
        String batchId;
        if (isAsync) {
            taskId = metadataString(request, PARENT_TASK_ID);
            batchId = metadataString(request, REMOTE_BATCH_ID);
            if (taskId.isBlank() || batchId.isBlank()) {
                log.warn("Skipping async continuation without parent task/batch id");
                closeTicket(pollTicket);
                return;
            }
            if (!isAsyncDelegationEnabled || asyncHooks == null) {
                log.warn("Async continuation rejected: async delegation is not enabled taskId={} batchId={}",
                        taskId, batchId);
                closeTicket(pollTicket);
                return;
            }
        } else {
            Object value = request == null || request.getMetadata() == null
                    ? null
                    : request.getMetadata().get(PARENT_TASK_ID);
            if (!(value instanceof String id) || id.isBlank()) {
                log.warn("Skipping A2A callback continuation without parent task id");
                closeTicket(pollTicket);
                return;
            }
            taskId = id;
            batchId = String.valueOf(request.getMetadata().getOrDefault(REMOTE_BATCH_ID, ""));
        }
        dispatch(new ContinuationKey(taskId, batchId, taskId + ":" + batchId), request, isAsync, true, pollTicket);
    }

    /**
     * Async continuation entry kept as a thin delegate for compatibility.
     *
     * @param request pre-claimed continuation request restored from the shadow
     */
    public void submitAsync(ServeRequest request) {
        submit(request);
    }

    private void dispatch(ContinuationKey key, ServeRequest request, boolean isAsync, boolean shouldDedupe,
            PollTicket pollTicket) {
        if (isStopped) {
            activeContinuations.remove(key.continuationId());
            closeTicket(pollTicket);
            return;
        }
        AtomicInteger marker = new AtomicInteger();
        if (shouldDedupe && activeContinuations.putIfAbsent(key.continuationId(), marker) != null) {
            log.debug("Skipping duplicate {} continuation taskId={} batchId={}", isAsync ? "async" : "A2A callback",
                    key.taskId(), key.batchId());
            // A duplicate submission means another attempt still owns the in-flight marker and
            // resume claim; only close this attempt's optional ticket and leave claim cleanup to
            // the active attempt (onDeferred is reserved for a dispatched-but-unadopted attempt).
            closeTicket(pollTicket);
            return;
        }
        AtomicInteger token = shouldDedupe ? marker : activeContinuations.get(key.continuationId());
        Executor target = isAsync && asyncExecutor != null ? asyncExecutor : executor;
        // CallerRunsPolicy may execute the entire continuation here. Never hold
        // the lifecycle lock across submission; continueTask rechecks shutdown.
        try {
            target.execute(() -> continueTask(key, request, isAsync, pollTicket, token));
        } catch (RejectedExecutionException ex) {
            if (isAsync) {
                log.warn("Async continuation executor rejected taskId={} batchId={}", key.taskId(), key.batchId(), ex);
                if (recoveryDeferredCallback != null) {
                    notifyDeferred(key, request, null, pollTicket, "CONTINUATION_REJECTED");
                } else {
                    removeMarker(key, token);
                    closeTicket(pollTicket);
                    scheduleRetry(key, request, true);
                }
            } else {
                removeMarker(key, token);
                closeTicket(pollTicket);
                log.warn("A2A callback continuation was rejected taskId={}", key.taskId(), ex);
            }
        }
    }

    private void continueTask(ContinuationKey key, ServeRequest request, boolean isAsync, PollTicket pollTicket,
            AtomicInteger token) {
        if (isStopped) {
            removeMarker(key, token);
            closeTicket(pollTicket);
            return;
        }
        boolean isRetryPending = false;
        try {
            Optional<ContinuationTarget> target = prepareContinuation(key, request, isAsync, pollTicket);
            if (target.isEmpty()) {
                if (recoveryDeferredCallback == null) {
                    closeTicket(pollTicket);
                }
                return;
            }
            isRetryPending = dispatchContinuation(target.get(), key, request, isAsync);
        } finally {
            if (!isRetryPending) {
                removeMarker(key, token);
            }
        }
    }

    private void removeMarker(ContinuationKey key, AtomicInteger token) {
        if (token != null) {
            activeContinuations.remove(key.continuationId(), token);
        } else {
            activeContinuations.remove(key.continuationId());
        }
    }

    private Optional<ContinuationTarget> prepareContinuation(ContinuationKey key, ServeRequest request,
            boolean isAsync, PollTicket pollTicket) {
        try {
            return isAsync
                    ? prepareAsyncContinuation(key.taskId(), key.batchId(), request, pollTicket)
                    : prepareSyncContinuation(key.taskId());
        } catch (RuntimeException | Error failure) {
            if (failure instanceof Error fatal) {
                throw fatal;
            }
            if (failure instanceof RuntimeException error) {
                if (isAsync) {
                    log.warn("Async continuation failed taskId={} batchId={}", key.taskId(), key.batchId(), error);
                    deferOrFailAsync(key, request, pollTicket, "CONTINUATION_PREPARE_FAILED");
                    return Optional.empty();
                }
                closeTicket(pollTicket);
                throw error;
            }
            return Optional.empty();
        }
    }

    private boolean dispatchContinuation(ContinuationTarget target, ContinuationKey key, ServeRequest request,
            boolean isAsync) {
        try {
            target.agentExecutor().continueTask(target.context(), request,
                    new AgentEmitter(target.context(), target.queue()));
            return false;
        } catch (A2AError error) {
            if (isAsync && recoveryDeferredCallback != null && isRecoverableDeferred(error)) {
                notifyDeferred(key, request, target, target.pollTicket(),
                        "CONTINUATION_DEFERRED:" + error.getMessage());
                return false;
            }
            return handleContinuationRejection(error, key, request, isAsync);
        } catch (RuntimeException | Error failure) {
            if (failure instanceof Error fatal) {
                throw fatal;
            }
            if (failure instanceof RuntimeException error) {
                if (isAsync) {
                    log.warn("Async continuation dispatch failed taskId={} batchId={}", key.taskId(), key.batchId(),
                            error);
                    if (recoveryDeferredCallback != null) {
                        notifyDeferred(key, request, target, target.pollTicket(), "CONTINUATION_DISPATCH_FAILED");
                    } else {
                        failAsyncResume(key.taskId(), key.batchId(), request);
                    }
                    return false;
                }
                log.warn("A2A callback continuation failed taskId={}", key.taskId(), error);
                throw error;
            }
            return false;
        } finally {
            if (target.pollTicket() != null && target.executionTicket() == null) {
                target.pollTicket().closeIfCurrent();
            }
            target.queue().close(false, true);
        }
    }

    private boolean handleContinuationRejection(A2AError error, ContinuationKey key, ServeRequest request,
            boolean isAsync) {
        if (isAsync) {
            if (isAdmissionRejection(error)) {
                return scheduleRetry(key, request, true);
            }
            log.warn("Async continuation rejected taskId={} batchId={} code={} message={}", key.taskId(), key.batchId(),
                    error.getCode(), error.getMessage());
            failAsyncResume(key.taskId(), key.batchId(), request);
            return false;
        }
        if (isAdmissionRejection(error)) {
            // scheduleRetry logs its own outcome (retry scheduled or budget exhausted)
            return scheduleRetry(key, request, false);
        }
        log.warn("A2A callback continuation rejected taskId={} code={} message={}", key.taskId(), error.getCode(),
                error.getMessage());
        return false;
    }

    private Optional<ContinuationTarget> prepareSyncContinuation(String taskId) {
        Optional<Task> task = awaitInputRequired(taskId);
        if (task.isEmpty()) {
            log.warn("A2A callback continuation parent is unavailable or not resumable taskId={}", taskId);
            return Optional.empty();
        }
        A2AAgentExecutor agentExecutor = agentExecutorProvider.getIfAvailable();
        if (agentExecutor == null) {
            log.warn("A2A callback continuation has no agent executor taskId={}", taskId);
            return Optional.empty();
        }
        return Optional.of(buildTarget(task.get(), agentExecutor));
    }

    private Optional<ContinuationTarget> prepareAsyncContinuation(String taskId, String batchId,
            ServeRequest request, PollTicket pollTicket) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null) {
            return Optional.empty();
        }
        String roundToken = metadataString(request, ROUND_TOKEN);
        ContinuationKey key = new ContinuationKey(taskId, batchId, taskId + ":" + batchId);
        Task parent;
        try (AsyncParentGate.Permit permit = hooks.parentGate().acquire(taskId)) {
            Optional<AsyncRoundSnapshot> snapshotOpt = hooks.roundSnapshot(taskId);
            if (snapshotOpt.isEmpty()) {
                log.warn("Async continuation shadow missing; refusing normal execution fallback taskId={} batchId={}",
                        taskId, batchId);
                deferOrFailAsync(key, request, pollTicket, "SHADOW_MISSING");
                return Optional.empty();
            }
            AsyncRoundSnapshot snapshot = snapshotOpt.get();
            parent = taskStore.get(taskId);
            String rejectCode = RemoteAsyncDelegationSink.asyncContinuationRejectCode(snapshot, batchId, roundToken,
                    hooks.isPreClaimedResume(request, batchId),
                    RemoteAsyncDelegationSink.parentTaskMatchesBatch(parent, batchId));
            if (!rejectCode.isEmpty()) {
                log.warn("Async continuation rejected taskId={} batchId={} reason={} state={}", taskId, batchId,
                        rejectCode, snapshot.state());
                deferOrFailAsync(key, request, pollTicket, rejectCode);
                return Optional.empty();
            }
            if (!validateTargetedMembers(request, snapshot)) {
                log.warn("Async continuation member correlation mismatch taskId={} batchId={}", taskId, batchId);
                deferOrFailAsync(key, request, pollTicket, "MEMBER_CORRELATION_MISMATCH");
                return Optional.empty();
            }
            if (parent == null || parent.status() == null
                    || parent.status().state() != TaskState.TASK_STATE_INPUT_REQUIRED) {
                log.warn("Async continuation parent is unavailable or not resumable taskId={} batchId={}", taskId,
                        batchId);
                deferOrFailAsync(key, request, pollTicket, "PARENT_NOT_RESUMABLE");
                return Optional.empty();
            }
        }
        A2AAgentExecutor agentExecutor = agentExecutorProvider.getIfAvailable();
        if (agentExecutor == null) {
            log.warn("Async continuation has no agent executor taskId={} batchId={}", taskId, batchId);
            deferOrFailAsync(key, request, pollTicket, "NO_AGENT_EXECUTOR");
            return Optional.empty();
        }
        return buildAsyncTarget(parent, agentExecutor, key, request, pollTicket);
    }

    private Optional<ContinuationTarget> buildAsyncTarget(Task parent, A2AAgentExecutor agentExecutor,
            ContinuationKey key, ServeRequest request, PollTicket pollTicket) {
        ServerCallContext callContext = new ServerCallContext(UnauthenticatedUser.INSTANCE, new ConcurrentHashMap<>(),
                Set.of());
        RequestContext context;
        try {
            context = new RequestContext.Builder().setTaskId(parent.id()).setContextId(parent.contextId())
                    .setTask(parent).setServerCallContext(callContext).build();
        } catch (A2AError invalid) {
            closeTicket(pollTicket);
            deferOrFailAsync(key, request, null, "REQUEST_CONTEXT_INVALID");
            return Optional.empty();
        }
        EventQueue queue = queueManager.createOrTap(parent.id());
        ExecutionTicket executionTicket = null;
        if (pollTicket != null && admissionRuntime != null) {
            TaskAdmissionRuntime.RecoveryContext recovery = new TaskAdmissionRuntime.RecoveryContext(callContext,
                    key.taskId(), key.batchId(), metadataString(request, ROUND_TOKEN), key.batchId());
            Optional<ExecutionTicket> bound = admissionRuntime.bindRecoveryExecution(pollTicket, recovery);
            if (bound.isEmpty()) {
                queue.close(false, true);
                closeTicket(pollTicket);
                deferOrFailAsync(key, request, null, "RECOVERY_BIND_FAILED");
                return Optional.empty();
            }
            executionTicket = bound.get();
        }
        return Optional.of(new ContinuationTarget(agentExecutor, context, queue, pollTicket, executionTicket));
    }

    private ContinuationTarget buildTarget(Task parent, A2AAgentExecutor agentExecutor) {
        RequestContext context = new RequestContext.Builder().setTaskId(parent.id())
                .setContextId(parent.contextId()).setTask(parent).build();
        EventQueue queue = queueManager.createOrTap(parent.id());
        return new ContinuationTarget(agentExecutor, context, queue, null, null);
    }

    private void closeTicket(PollTicket pollTicket) {
        if (pollTicket != null) {
            pollTicket.closeIfCurrent();
        }
    }

    private static boolean isRecoverableDeferred(A2AError error) {
        if (isAdmissionRejection(error)) {
            return true;
        }
        return error != null && error.getDetails() != null
                && "ADMISSION_TAKEOVER_FAILED".equals(String.valueOf(error.getDetails().get("businessCode")));
    }

    private void deferOrFailAsync(ContinuationKey key, ServeRequest request, PollTicket pollTicket, String reason) {
        if (recoveryDeferredCallback != null) {
            notifyDeferred(key, request, null, pollTicket, reason);
        } else {
            closeTicket(pollTicket);
            failAsyncResume(key.taskId(), key.batchId(), request);
        }
    }

    private void notifyDeferred(ContinuationKey key, ServeRequest request, ContinuationTarget target,
            PollTicket pollTicket, String reason) {
        ExecutionTicket executionTicket = target == null ? null : target.executionTicket();
        RecoveryDeferredCallback callback = recoveryDeferredCallback;
        // Clear the in-flight marker before the callback publishes READY_TO_RESUME/re-adds discovery so a
        // concurrent pending-advance tick cannot observe READY while the old attempt still owns the marker.
        activeContinuations.remove(key.continuationId());
        if (callback == null) {
            closeTicket(pollTicket);
            if (executionTicket != null) {
                executionTicket.abandonBeforeStart();
            }
            failAsyncResume(key.taskId(), key.batchId(), request);
            return;
        }
        callback.onDeferred(new RecoveryDeferredCallback.RecoveryDeferred(key.taskId(), key.batchId(),
                metadataString(request, ROUND_TOKEN), key.batchId(), reason, executionTicket));
        if (executionTicket == null) {
            closeTicket(pollTicket);
        }
    }

    private void failAsyncResume(String taskId, String batchId, ServeRequest request) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null) {
            return;
        }
        try {
            hooks.failResume(taskId, batchId, metadataString(request, ROUND_TOKEN), "RESUME_FAILED");
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | java.util.concurrent.CompletionException ex) {
            log.warn("Failed to record async resume failure taskId={} batchId={}", taskId, batchId, ex);
        }
    }

    private record ContinuationKey(String taskId, String batchId, String continuationId) {
    }

    private record ContinuationTarget(A2AAgentExecutor agentExecutor, RequestContext context, EventQueue queue,
            PollTicket pollTicket, ExecutionTicket executionTicket) {
    }

    private static boolean validateTargetedMembers(ServeRequest request, AsyncRoundSnapshot snapshot) {
        Object rawInputs = request.getMetadata() == null ? null : request.getMetadata().get(REMOTE_TOOL_INPUTS);
        if (!(rawInputs instanceof Map<?, ?> inputs) || inputs.isEmpty()) {
            return true;
        }
        Set<String> toolCallIds = new HashSet<>();
        for (Object key : inputs.keySet()) {
            toolCallIds.add(String.valueOf(key));
        }
        String rejectCode = RemoteAsyncDelegationSink.targetedMemberRejectCode(snapshot, toolCallIds,
                toolCallId -> metadataString(request, CORRELATION_METADATA), false);
        return rejectCode.isEmpty();
    }

    private static boolean isAsyncContinuationRequest(ServeRequest request) {
        if (request == null || request.getMetadata() == null) {
            return false;
        }
        return !metadataString(request, PRE_CLAIMED).isBlank()
                || !metadataString(request, ROUND_TOKEN).isBlank();
    }

    private static String metadataString(ServeRequest request, String key) {
        if (request == null || request.getMetadata() == null) {
            return "";
        }
        Object value = request.getMetadata().get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Publishes a parent task input-required status update through the SDK main queue
     * and event-bus processor.
     *
     * <p>A queue is obtained with {@link QueueManager#createOrTap(String)} so the projected
     * INPUT_REQUIRED status is persisted even when the parent task has no active subscriber
     * (its queue was never created or was already closed); an existing main queue is reused so
     * active subscribers receive the distributed status event. The tapped child queue is closed
     * after publication without closing the main queue. The update is reported successful only
     * after the event pipeline drained and the projected status is visible in the task store.
     * Failures are logged and never thrown to the caller.</p>
     *
     * @param task parent task snapshot
     * @param message input-required status message carrying prompt and metadata
     * @return {@code true} when the projected INPUT_REQUIRED status was persisted
     */
    public boolean publishParentInputRequired(Task task, Message message) {
        if (task == null || task.id() == null || task.id().isBlank() || message == null || queueManager == null
                || taskStore == null) {
            return false;
        }
        EventQueue queue = null;
        try {
            queue = queueManager.createOrTap(task.id());
            RequestContext context = new RequestContext.Builder().setTaskId(task.id())
                    .setContextId(task.contextId()).setTask(task).build();
            new AgentEmitter(context, queue).requiresInput(message);
            if (!A2AAgentExecutor.closeWhenDrained(queue, task.id(), INPUT_REQUIRED_PUBLISH_TIMEOUT_MS)) {
                log.warn("Parent input-required event did not drain taskId={}", task.id());
                return false;
            }
            return isInputRequiredPersisted(taskStore.get(task.id()), message);
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Failed to publish parent input-required event taskId={}", task.id(), ex);
            return false;
        } finally {
            closeTappedQueue(queue, task.id());
        }
    }

    private static boolean isInputRequiredPersisted(Task persisted, Message expected) {
        if (persisted == null || persisted.status() == null
                || persisted.status().state() != TaskState.TASK_STATE_INPUT_REQUIRED
                || persisted.status().message() == null) {
            return false;
        }
        Message actual = persisted.status().message();
        if (expected.equals(actual)) {
            return true;
        }
        return Objects.equals(A2aPartContent.extract(expected.parts()), A2aPartContent.extract(actual.parts()))
                && Objects.equals(expected.metadata(), actual.metadata());
    }

    private static void closeTappedQueue(EventQueue queue, String taskId) {
        if (queue == null) {
            return;
        }
        try {
            // Graceful close that notifies the parent main queue so the tapped child is detached;
            // the SDK keeps a non-finalized main queue open for active or late subscribers.
            queue.close(false, true);
        } catch (IllegalStateException | UnsupportedOperationException ex) {
            log.debug("Failed to close tapped input-required queue taskId={}", taskId, ex);
        }
    }

    /**
     * Wakes the existing executor for task-bound deferred input. Unlike callback
     * continuation this does not inspect remote batches or fabricate their results.
     *
     * @param request accepted input carrying its bound parent task ID
     */
    public void submitInput(ServeRequest request) {
        Object raw = request.getMetadata().get(PARENT_TASK_ID);
        if (isStopped || !(raw instanceof String taskId) || taskId.isBlank()) {
            return;
        }
        synchronized (lifecycleLock) {
            if (isStopped) {
                return;
            }
            if (activeInputs.add(taskId)) {
                // Never let CallerRunsPolicy execute business on the ingress receipt thread.
                scheduleInput(taskId, request, 0, 0);
            } else {
                inputWakeups.add(taskId);
            }
        }
    }

    private void dispatchInput(String taskId, ServeRequest request, int attempt) {
        if (isStopped) {
            return;
        }
        try {
            executor.execute(() -> deliverInput(taskId, request, attempt));
        } catch (RejectedExecutionException rejected) {
            retryInput(taskId, request, attempt);
        }
    }

    private void deliverInput(String taskId, ServeRequest request, int attempt) {
        A2AAgentExecutor agentExecutor = agentExecutorProvider.getIfAvailable();
        if (isStopped || agentExecutor == null || !agentExecutor.hasDeferredInput(request, taskId)) {
            finishInput(taskId, request, true);
            return; // Active owner consumes it, or wakes us again after completing projection.
        }
        Task task = taskStore.get(taskId);
        if (task == null || task.status() == null || task.status().state().isFinal()) {
            agentExecutor.discardDeferredInput(request, taskId);
            finishInput(taskId, request, false);
            return;
        }
        if (task.status().state() != TaskState.TASK_STATE_INPUT_REQUIRED) {
            retryInput(taskId, request, attempt);
            return;
        }
        RequestContext context = new RequestContext.Builder().setTaskId(taskId).setContextId(task.contextId())
                .setTask(task).build();
        EventQueue queue = queueManager.createOrTap(taskId);
        boolean shouldRetry = false;
        boolean isDelivered = false;
        try {
            agentExecutor.executeDeferred(context, request, new AgentEmitter(context, queue));
            isDelivered = true;
        } catch (A2AError error) {
            if (isAdmissionRejection(error)) {
                shouldRetry = true;
                retryInput(taskId, request, attempt);
            } else {
                log.warn("Deferred input rejected taskId={}", taskId, error);
            }
        } catch (IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException error) {
            log.warn("Deferred input dispatch failed taskId={}", taskId, error);
        } finally {
            queue.close(false, true);
            if (!shouldRetry) {
                finishInput(taskId, request, isDelivered);
            }
        }
    }

    private void finishInput(String taskId, ServeRequest request, boolean isDelivered) {
        synchronized (lifecycleLock) {
            activeInputs.remove(taskId);
            boolean shouldWake = inputWakeups.remove(taskId);
            // Release may request another dispatch while the current delivery is still active.
            if (isDelivered && shouldWake) {
                submitInput(request);
            }
        }
    }

    private void retryInput(String taskId, ServeRequest request, int attempt) {
        if (attempt >= MAX_ADMISSION_RETRIES) {
            finishInput(taskId, request, false);
            log.warn("Deferred input remains pending after dispatch retries taskId={}; client may resubmit", taskId);
            return;
        }
        scheduleInput(taskId, request, attempt + 1, retryBaseDelayMs << attempt);
    }

    private void scheduleInput(String taskId, ServeRequest request, int attempt, long delayMs) {
        synchronized (lifecycleLock) {
            if (isStopped) {
                activeInputs.remove(taskId);
                return;
            }
            final ScheduledFuture<?>[] scheduled = new ScheduledFuture<?>[1];
            try {
                scheduled[0] = retryScheduler.schedule(() -> {
                    synchronized (lifecycleLock) {
                        pendingRetries.remove(scheduled[0]);
                    }
                    dispatchInput(taskId, request, attempt);
                }, delayMs, TimeUnit.MILLISECONDS);
                pendingRetries.add(scheduled[0]);
            } catch (RejectedExecutionException rejected) {
                finishInput(taskId, request, false);
                log.warn("Deferred input scheduler unavailable taskId={}; client may resubmit", taskId);
            }
        }
    }

    /**
     * Stops the retry scheduler and discards pending retries. Continuations that
     * are already running on the shared executor are not interrupted.
     */
    public void shutdown() {
        synchronized (lifecycleLock) {
            isStopped = true;
            pendingRetries.forEach(future -> future.cancel(false));
            pendingRetries.clear();
            activeContinuations.clear();
            activeInputs.clear();
            inputWakeups.clear();
            if (isRetrySchedulerOwned) {
                retryScheduler.shutdownNow();
            }
        }
    }

    /**
     * Schedules a delayed re-dispatch for an admission-rejected continuation.
     *
     * <p>The continuation marker is kept while a retry is pending so duplicate
     * submissions stay suppressed. Each retry re-validates the parent task state
     * via {@link #awaitInputRequired}, aborting safely if the task was resumed
     * or finalized by someone else meanwhile.
     *
     * @param key the continuation identity
     * @param request the serve request to re-dispatch
     * @param isAsync whether this is an async delegation continuation
     * @return {@code true} if a retry was scheduled; {@code false} if the retry
     *         budget was exhausted or the scheduler is shutting down
     */
    private boolean scheduleRetry(ContinuationKey key, ServeRequest request, boolean isAsync) {
        AtomicInteger retries = activeContinuations.get(key.continuationId());
        if (retries == null) {
            handleMissingRetry(key, request, isAsync);
            return false;
        }
        int attempt = retries.incrementAndGet();
        if (attempt > MAX_ADMISSION_RETRIES) {
            handleExhaustedRetry(key, request, isAsync);
            return false;
        }
        long delayMs = withRetryJitter(retryBaseDelayMs << (attempt - 1));
        log.info("A2A continuation deferred by admission control, retry scheduled taskId={} batchId={} "
                + "attempt={} delayMs={} async={}", key.taskId(), key.batchId(), attempt, delayMs, isAsync);
        return scheduleRetryTask(key, request, isAsync, delayMs);
    }

    private void handleMissingRetry(ContinuationKey key, ServeRequest request, boolean isAsync) {
        if (isAsync) {
            failAsyncResume(key.taskId(), key.batchId(), request);
        }
    }

    private void handleExhaustedRetry(ContinuationKey key, ServeRequest request, boolean isAsync) {
        activeContinuations.remove(key.continuationId());
        if (isAsync) {
            log.warn("Async continuation failed after {} admission retries taskId={} batchId={}",
                    MAX_ADMISSION_RETRIES, key.taskId(), key.batchId());
            failAsyncResume(key.taskId(), key.batchId(), request);
            return;
        }
        log.warn(
                "A2A callback continuation dropped after {} admission retries taskId={} batchId={} "
                        + "conversationId={} -- parent task stays in INPUT_REQUIRED until client resume",
                MAX_ADMISSION_RETRIES, key.taskId(), key.batchId(), request.getConversationId());
    }

    private boolean scheduleRetryTask(ContinuationKey key, ServeRequest request, boolean isAsync, long delayMs) {
        synchronized (lifecycleLock) {
            if (isStopped) {
                if (isAsync) {
                    failAsyncResume(key.taskId(), key.batchId(), request);
                }
                return false;
            }
            try {
                ScheduledFuture<?>[] scheduled = new ScheduledFuture<?>[1];
                scheduled[0] = retryScheduler.schedule(() -> {
                    synchronized (lifecycleLock) {
                        pendingRetries.remove(scheduled[0]);
                    }
                    dispatch(key, request, isAsync, false, null);
                }, delayMs, TimeUnit.MILLISECONDS);
                pendingRetries.add(scheduled[0]);
                return true;
            } catch (RejectedExecutionException ex) {
                activeContinuations.remove(key.continuationId());
                log.warn("A2A continuation retry scheduling failed during shutdown taskId={}", key.taskId(), ex);
                if (isAsync) {
                    failAsyncResume(key.taskId(), key.batchId(), request);
                }
                return false;
            }
        }
    }

    private static boolean isAdmissionRejection(A2AError error) {
        Integer code = error.getCode();
        if (code == null || code != A2AErrorCodes.INTERNAL.code() || error.getDetails() == null
                || !(error.getDetails().get("businessCode") instanceof String businessCode)) {
            return false;
        }
        return TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED.equals(businessCode)
                || TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED.equals(businessCode)
                || TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE.equals(businessCode)
                || "CONVERSATION_BUSY".equals(businessCode);
    }

    /**
     * Applies a bounded random jitter of ±20% to the backoff delay so that
     * multiple runtime instances rejected by the same admission gate do not
     * retry in lockstep (thundering herd).
     *
     * @param baseDelayMs the exponential backoff base delay
     * @return the jittered delay in milliseconds
     */
    private static long withRetryJitter(long baseDelayMs) {
        double factor = 1.0 + ThreadLocalRandom.current().nextDouble(-RETRY_JITTER_RATIO, RETRY_JITTER_RATIO);
        return Math.max(0L, BigDecimal.valueOf(baseDelayMs).multiply(BigDecimal.valueOf(factor))
                .setScale(0, RoundingMode.HALF_UP).longValue());
    }

    private Optional<Task> awaitInputRequired(String taskId) {
        Instant deadline = Instant.now().plus(INPUT_REQUIRED_WAIT);
        while (!isStopped && Instant.now().isBefore(deadline)) {
            Task task = taskStore.get(taskId);
            if (task != null && task.status() != null) {
                if (task.status().state() == TaskState.TASK_STATE_INPUT_REQUIRED) {
                    return Optional.of(task);
                }
                if (task.status().state().isFinal()) {
                    return Optional.empty();
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(INPUT_REQUIRED_POLL_MS).toNanos());
            if (Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Builds the retry scheduler worker threads: named daemons with a logging
     * uncaught-exception handler. Extends Spring's customizable factory so
     * thread creation stays managed by the pool's factory API.
     */
    private static final class RetryThreadFactory extends CustomizableThreadFactory {
        RetryThreadFactory() {
            super("a2a-continuation-retry-");
            setDaemon(true);
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = super.newThread(runnable);
            thread.setUncaughtExceptionHandler((t, ex) -> log
                    .warn("Uncaught exception on continuation retry scheduler thread={}", t.getName(), ex));
            return thread;
        }
    }
}
